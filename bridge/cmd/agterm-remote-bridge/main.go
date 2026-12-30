// Command agterm-remote-bridge serves the phone's verbs over pinned mutual TLS.
//
// It has one subcommand, `undo-fit`, which is the other end of the same program: run by agterm's
// command palette on the Mac, it asks the running bridge over its control socket to put the window
// and the pane back. See undofit.go.
//
// It has no pty of its own. Every session it can name belongs to agterm, and this process reaches
// them the same way a person's own terminal does: over agterm's control socket, one command at a
// time, from a closed set it constructs itself. Nothing a caller sends becomes an agterm command.
//
// # It is a child process, not a service
//
// This binary is started by the menu-bar app that owns the Mac side, and it is meant to die with
// it. There is no launchd job, no plist and no installer: the app knows where its own state
// directory is and passes it, along with the address it decided to listen on. That is why there are
// flags here and no configuration file - the parent already holds every one of these answers, and a
// file would be a second copy of them that can disagree.
//
// Dying with the parent is not left to the operating system, which does not do it: a child is
// re-parented and keeps running. --parent-pid names the process to follow and internal/parent polls
// it, so a crashed app cannot leave a listener on the owner's exposed port with nothing left that
// could close it.
//
// # No default address, ever
//
// --listen has no default and the program refuses to start without it. The address a phone dials
// belongs to the person running the bridge; a default is a value that ends up committed, then
// documented, then depended on. The same goes for --state-dir: the identity and the paired phones
// are the owner's, and guessing a path for them is how a bridge ends up trusting a directory nobody
// meant it to read.
package main

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"flag"
	"fmt"
	"io"
	"io/fs"
	"log"
	"net"
	"os"
	"os/signal"
	"path/filepath"
	"syscall"
	"time"

	"github.com/isachivka/agterm-remote/bridge/internal/agterm"
	"github.com/isachivka/agterm-remote/bridge/internal/api"
	"github.com/isachivka/agterm-remote/bridge/internal/control"
	"github.com/isachivka/agterm-remote/bridge/internal/enroll"
	"github.com/isachivka/agterm-remote/bridge/internal/frontdoor"
	"github.com/isachivka/agterm-remote/bridge/internal/hop"
	"github.com/isachivka/agterm-remote/bridge/internal/listener"
	"github.com/isachivka/agterm-remote/bridge/internal/logfile"
	"github.com/isachivka/agterm-remote/bridge/internal/parent"
	"github.com/isachivka/agterm-remote/bridge/internal/pinning"
	"github.com/isachivka/agterm-remote/bridge/internal/trust"
)

// Bounds on the log. Roughly 4 MB of disk in total, which is generous for one line per request and
// one line per window of failed handshakes, and is a ceiling rather than a hope.
const (
	logMaxBytes = 1 << 20
	logKeep     = 3
)

// The bridge's own certificate and key, inside the state directory.
const (
	certFile = "bridge-cert.pem"
	keyFile  = "bridge-key.pem"
	// The on-link pair, kept apart from the identity above by name so nothing can confuse the two.
	// **This one is not an identity.** No phone pins it, nothing validates it, and it may be deleted
	// at any time - the next start mints another.
	onLinkCertFile = "on-link-cert.pem"
	onLinkKeyFile  = "on-link-key.pem"
)

// identityLifetime is how long a minted bridge identity is valid for, and it is deliberately longer
// than the machine it runs on.
//
// An expiry on a pinned self-signed certificate buys an attacker nothing - there is no issuer whose
// compromise it limits and no revocation it stands in for - and it guarantees a day the owner's
// phone stops working, most likely while they are away from the only machine that could fix it.
const identityLifetime = 20 * 365 * 24 * time.Hour

// How long a process that LOST the minting race waits for the winner to finish writing the pair.
//
// Two starts against the same empty state directory both see no identity and both mint one. Only
// one of them may install it, and the other has to end up holding the winner's certificate rather
// than its own - so it waits for a file it can see is being written. The budget is generous because
// the cost of being wrong is asymmetric: waiting two seconds on a first start is nothing, and
// giving up early means starting with a key that does not match the certificate the phone pinned.
const (
	identityWaitBudget = 2 * time.Second
	identityWaitStep   = 10 * time.Millisecond
)

// readyLine is the exact text this bridge prints once its listener is BOUND and it can answer.
//
// **It is a contract with the macOS app, not a log message.** That app spawns this process and has
// no other way to tell a bridge that is working from one macOS froze at exec - a quarantined copy
// returns a pid, never reaches main, writes nothing and never exits, so "the process exists" is true
// of both. The app waits for this line and stops a child that has not printed it within its ceiling.
//
// So it must be printed AFTER the listener is bound and BEFORE anything that could block, and it
// must not be reworded casually: TestTheReadyLineIsPrintedOnceTheListenerIsBound holds this side, and
// a test in the macOS package reads this constant out of this file and compares it with the string
// that app looks for. Changing the text here fails there, which is the point.
const readyLine = "ready: listening on"

func main() {
	if len(os.Args) > 1 && (os.Args[1] == "voice-mic" || os.Args[1] == "voice-catalog") {
		if err := localVoice(os.Args[1:]); err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
		return
	}
	// Decide local subcommands before parsing daemon flags.
	// See undofit.go.
	if handled, code := subcommand(os.Args[1:], os.Stdout, os.Stderr, notify); handled {
		os.Exit(code)
	}

	listen := flag.String("listen", "", "host:port to listen on (required)")
	advertise := flag.String("advertise", "", "host:port a phone should dial; empty means the bound address")
	socket := flag.String("socket", "", "agterm control socket; empty means the default")
	stateDir := flag.String("state-dir", "", "directory holding identity and paired peers (required)")
	logPath := flag.String("log", "", "log file; empty means stderr")
	lanCert := flag.String("lan-cert", "", "certificate for the on-link hop; set with -lan-key to supply your own instead of the minted one")
	lanKey := flag.String("lan-key", "", "key for -lan-cert")
	parentPID := flag.Int("parent-pid", 0, "exit when this pid goes away; 0 disables")
	agentListen := flag.String("agent-listen", "", "LAN ip:port for the agent door (MCP over HTTP, API keys); empty means no agent door")
	agentAllow := flag.String("agent-allow", "", "comma-separated CIDRs the agent door accepts connections from; default loopback and RFC 1918")
	pagesOn := flag.Bool("pages", false, "let a paired phone show the reviews and HTML pages open in agterm")
	flag.Parse()

	if *listen == "" || *stateDir == "" {
		fmt.Fprintln(os.Stderr, "--listen and --state-dir are required")
		os.Exit(2)
	}
	// A negative pid is not a process this or any other program can wait on, so it is a typo rather
	// than an instruction. Refused here rather than logged verbatim: a flag that accepts a value it
	// can never act on is a flag that reports success for a mistake.
	if *parentPID < 0 {
		fmt.Fprintln(os.Stderr, "--parent-pid must be a pid, or 0 to disable")
		os.Exit(2)
	}
	// Resolved before anything starts, so a typo is a refusal at the command line rather than a
	// bridge that runs and mints codes nobody can use.
	if err := checkLanFlags(*lanCert, *lanKey); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(2)
	}
	if err := run(*listen, *advertise, *socket, *stateDir, *logPath, *lanCert, *lanKey, *parentPID, *agentListen, *agentAllow, *pagesOn); err != nil {
		log.Fatalf("agterm-remote-bridge: %v", err)
	}
}

// advertised is the address the QR code names: what the owner said a phone should dial, or the
// address this process is bound to when they said nothing.
//
// # Why the two are not the same question, which cost this project two failed pairings once already
//
// **A bridge binds an address; a phone dials a different one.** The Mac app binds the wildcard on
// purpose - the owner's Mac has no idea which of its interfaces the router forwards to - so the bound
// address is `0.0.0.0:8444`, which is every interface and therefore not one a phone can connect to. A
// code carrying it looks perfect on screen and fails on the phone, which is the worst shape a failure
// can take here: there is nothing on either screen to look at.
//
// The router's other trick is the same fact in a second place: one that publishes 8443 and delivers
// to 8444 on this Mac means the port in the code and the port in the bind are different numbers.
//
// So the two are separate inputs. Nothing here validates what it is given - see control.dialTarget,
// where the reasoning for refusing to apply a host policy is written out, and where the refusal that
// used to live there broke the emulator's own pairing path. An empty value means "they are the same",
// which is the straight-through case and the one a person running this by hand from a terminal gets.
func advertised(advertise, bound string) string {
	if advertise == "" {
		return bound
	}
	return advertise
}

// checkLanFlags refuses a half-supplied on-link certificate. Both or neither: one alone is a
// half-configured hop, and the failure it produces - a proxy that cannot talk to this port - is exactly
// the one the pair exists to fix.
//
// The scheme flag and the on-link flag that used to sit beside these are gone: the port serves TLS
// and plain HTTP alike, decided per connection by internal/hop, so there is no combination left that
// describes a bridge nothing can reach.
func checkLanFlags(lanCert, lanKey string) error {
	if (lanCert == "") != (lanKey == "") {
		return errors.New("--lan-cert and --lan-key must both be set, or neither")
	}
	return nil
}

func run(listenAddr, advertiseAddr, socketPath, stateDir, logPath string, lanCert, lanKey string, parentPID int, agentListen, agentAllow string, pagesOn bool) error {
	// The log first, so that everything below reports where the owner will look for it rather than
	// on a stderr the parent may not be keeping.
	if logPath != "" {
		lf, err := logfile.Open(logPath, logMaxBytes, logKeep)
		if err != nil {
			return fmt.Errorf("log: %w", err)
		}
		defer lf.Close()
		// The file AND stderr. The Mac app keeps the last of stderr to turn a failed bind into a
		// sentence in its menu; the file is where a running bridge's day goes - which pane was held,
		// what was typed where, why a put-back failed - the questions that cannot be answered from a
		// buffer that holds a few hundred bytes of the end.
		log.SetOutput(io.MultiWriter(log.Writer(), lf))
	}

	// The peer list, which may be empty. **An unpaired bridge starts and listens.**
	//
	// The alternative - refusing to start until a phone is paired - would make enrolment impossible
	// to reach, since enrolment happens over this listener. An empty list accepts nobody, so the
	// door is shut in the only sense that matters; it is not also locked against the person holding
	// the key.
	//
	// **The list is consulted PER CONNECTION, not snapshotted here.** This used to be a snapshot
	// taken at startup, with a note saying that whatever added enrolment had to close it - because a
	// phone that enrolled while the bridge was running was written to disk and then not accepted
	// until a restart. enroll.ServerConfigFor closes it: it decides the branch in
	// GetConfigForClient, so it asks this store for its certificates on the handshake that needs
	// them, and a phone that enrolled a second ago connects.
	//
	// enroll.NewPinnedClients is what keeps that affordable, and it is now the ONLY thing that parses
	// what the store holds. A parse per stored phone per handshake - and a log line per handshake the
	// moment one stored certificate goes bad - is the wrong shape for this path; the cache parses once
	// per version of the list and is keyed on the list's own bytes, so nothing has to remember to
	// invalidate it. A phone that enrols is picked up by the next handshake, which the end-to-end test
	// in internal/enroll measures rather than assumes.
	peers, err := trust.Open(stateDir)
	if err != nil {
		return err
	}

	// The state directory's mode is part of what authenticates the LOCAL control socket, so it is
	// enforced rather than assumed.
	//
	// trust.Open creates the directory 0700, but MkdirAll applies a mode only when it CREATES - a
	// directory the parent made at 0755, or one an older run left behind, keeps whatever it has.
	// This used to be asserted in a comment two lines further down and was simply not true in that
	// case, which left peers.json and the resize cache readable by anyone on the machine.
	//
	// Not fatal if the chmod fails: the key is written 0600 and the control socket is chmod'ed 0600
	// in its own package, so this is the outer of two layers rather than the only one.
	if err := os.Chmod(stateDir, 0o700); err != nil {
		log.Printf("could not set the state directory to 0700: %v", err)
	}

	own, err := identity(stateDir)
	if err != nil {
		return err
	}

	if socketPath == "" {
		socketPath = agterm.DefaultSocketPath()
	}
	// The resize cache lives in the state directory, whose mode was set above. It holds a
	// points-per-column line per display and the geometry to put back - no session name, no text.
	client := agterm.New(socketPath)
	handler := api.New(client, stateDir)

	// The enrolment window.
	//
	// **One thing in this binary can open it, and it is the local control socket.** That used to be
	// nothing at all, and the note here said so; it was a gate on something for a while, because the
	// listener handed every completed handshake to the API handler whatever it had negotiated, so an
	// open window would have meant a connection reaching the API with no client certificate. The
	// dispatch in internal/listener is that missing half - `agterm/enroll-1` reaches enrolment and
	// nothing else - and the control socket is now wired to `pair-open` further down.
	//
	// So the property internal/enroll's anonymous branch rests on - "a window is seconds of the
	// bridge's life and requires a person at the Mac" - is held by two things and neither is a habit:
	// enroll.MaxTTL caps the seconds, and the control socket's 0600 on a path with no address off this
	// machine is the person.
	//
	// With no window open, this bridge offers `agterm/api-1` and nothing else, exactly as before the
	// split. Constructed rather than left nil because "closed" is a state this type has and nil is not
	// one.
	window := enroll.NewWindow(time.Now)

	// The bridge's own certificate, parsed, because enrolment hands it to the phone: the QR code
	// carried only a fingerprint, and pinning compares bytes.
	leaf, err := leafOf(own)
	if err != nil {
		return err
	}

	// false: this bridge may stand behind a TLS-terminating proxy, and behind one every
	// connection's peer is the proxy rather than the caller. Per-source blocking over a single
	// collapsed source is a global ceiling wearing a per-source costume - five failed handshakes
	// and everybody is refused, the owner included. The concurrency bound in the listener does the
	// real work either way. See internal/listener, where the argument exists precisely so this is
	// said rather than defaulted.
	//
	// The enrolment side, as one object rather than five arguments to a function: it owns the rate
	// limit over the only log line an anonymous caller can cause, and that limit is per bridge rather
	// than per process.
	//
	// Nothing here has to remember to flush it. The listener defers that alongside its own failure
	// counter, so the guarantee comes from the type that owns the accept loop rather than from
	// whoever writes the next entry point - which is the same reason its handshake-failure aggregate
	// has never depended on a caller either.
	enrolment := enroll.NewHandler(window, peers, leaf, pairedPhone)
	pinned := enroll.NewPinnedClients(peers).Certificates
	if pagesOn {
		handler.EnablePages(pinned)
	}

	// The third argument is what a connection that negotiated `agterm/enroll-1` reaches, and the
	// switch in listener.accept is what guarantees it reaches nothing else. Everything enrolment
	// needs is held by that handler rather than reachable from the API one: the window, the trust
	// store, this bridge's certificate.
	srv := listener.New(
		enroll.ServerConfigFor(own, pinned, window),
		handler,
		enrolment,
		false)

	tcp, err := net.Listen("tcp", listenAddr)
	if err != nil {
		return fmt.Errorf("listen: %w", err)
	}
	defer tcp.Close()

	// **One port, TLS or plain, decided per connection - and nobody is asked.**
	//
	// A router that publishes this Mac by proxying it may insist on speaking HTTPS to its backend;
	// a tunnel may speak plain HTTP to it; a phone with a forwarded port dials it directly. This
	// used to be a flag, set from a popup with three answers, and two real setups in two days got
	// it wrong the same way. internal/hop answers whatever arrives by its first byte instead.
	//
	// The certificate authenticates nothing - nothing validates it - so it is minted here rather than
	// demanded, and reused across restarts so a router that caches it is not surprised. -lan-cert
	// stays for somebody who wants to supply their own. The security of this service lives in the
	// pinned mTLS INSIDE the stream, unaffected by how the hop was dressed.
	if lanCert == "" {
		var err error
		lanCert, lanKey, err = onLinkIdentity(stateDir)
		if err != nil {
			return err
		}
	}
	pair, err := tls.LoadX509KeyPair(lanCert, lanKey)
	if err != nil {
		return fmt.Errorf("on-link certificate: %w", err)
	}
	// No client auth: whatever proxies to this port has no certificate to present, and
	// authentication is not this layer's job.
	tcp = hop.Listen(tcp, &tls.Config{
		Certificates: []tls.Certificate{pair},
		MinVersion:   tls.VersionTLS12,
	})
	log.Printf("on-link hop serves TLS and plain HTTP alike (opportunistic; authenticates nothing)")

	// A proxy in front may terminate its own TLS and reconnect over the LAN, so a client
	// certificate cannot survive the trip and the pinned mTLS has to run INSIDE the proxied stream.
	// The front door is a net.Listener, so the listener above is unchanged and never learns that a
	// proxy, an HTTP request or a WebSocket frame exists. Pinning is not weakened to fit the proxy.
	ln := frontdoor.Listen(tcp)
	defer ln.Close()

	// The agent door, when the owner asked for one: its own port, its own authentication, nothing
	// shared with the phone's path but the verbs. See internal/agentdoor for what it is and why it is
	// not on this port.
	//
	// **Not fatal when it cannot bind**, and logged loudly instead. It is typically bound to the home
	// LAN address, which does not exist when the laptop is elsewhere - and a phone that stops working
	// on the road because an assistant at home cannot reach the Mac would be the wrong trade.
	if agentListen != "" {
		stopDoor, err := serveAgentDoor(agentListen, agentAllow, stateDir, client, handler, &tls.Config{
			Certificates: []tls.Certificate{pair},
			MinVersion:   tls.VersionTLS12,
		})
		if err != nil {
			log.Printf("agent door NOT serving: %v", err)
		} else {
			defer stopDoor()
		}
	}

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	go func() { <-ctx.Done(); ln.Close() }()

	// The address, and how many phones may reach it. No fingerprints: a fingerprint identifies the
	// owner's phone, this log is a file anything that can read the disk can read, and a count is
	// what a person needs in order to know whether pairing worked. No version banner and no build
	// identifier either - the restraint that keeps them off the wire keeps them out of the log.
	// The BOUND address, not the argument that produced it. `:8443` and `[::]:8443` are one truth
	// with two spellings, and the control socket's `status` reports the bound one - two spellings in
	// a log and a status reply is how somebody ends up comparing them and concluding the bridge moved.
	log.Printf("%s %s", readyLine, tcp.Addr())
	log.Printf("paired phones: %d", len(peers.Peers()))
	log.Printf("agterm socket %s", socketPath)
	// **This process exits with the app that started it.**
	//
	// There is no launchd job to notice that the menu-bar app is gone, so a crash there would
	// otherwise leave this bridge listening on the port its owner deliberately exposed to the
	// internet, with no user interface left anywhere that could close it.
	//
	// **stop() rather than os.Exit, and that is the whole reason the watchdog reports through a
	// callback instead of exiting for itself.** stop cancels the context above - the same one
	// SIGTERM cancels - so the listener closes, the control socket is removed, and a window this
	// bridge resized is put back the way it was found. An exit from inside the watcher would skip
	// every one of those and the owner would be left looking at the consequences of the second one.
	//
	// Zero is the mode a person running this by hand from a terminal gets: no watcher is started at
	// all, so the bridge lives until they stop it.
	if parentPID > 0 {
		log.Printf("watching parent pid %d", parentPID)
		parent.Watch(ctx, parentPID, parent.DefaultEvery, func() {
			log.Print("parent process is gone; exiting")
			stop()
		})
	}

	// The owner's way out of a tall fit, put in agterm's palette before anything could need it.
	// Best effort: agterm is often not up yet at login, and the fit path installs it again before
	// every claim, so a miss here costs nothing that the first press does not repair.
	handler.InstallPalette(ctx)

	// If a previous run died with the owner's window resized, put it back. Logged and not fatal: a
	// bridge that refuses to start because agterm is not up yet would be a worse outcome than a
	// window that stays narrow until the next resize.
	if err := handler.RestorePending(ctx); err != nil {
		log.Printf("%v", err)
	}

	// Same reasoning one step further: a crash mid-calibration leaves a session in their sidebar that
	// nothing else will ever clear, and litter in a tool that touches their machine costs trust.
	if err := handler.CloseStrayCalibrationSession(ctx); err != nil {
		log.Printf("%v", err)
	}

	// The LOCAL door: a unix socket in the state directory, for the owner's own commands on this
	// Mac. It is not a second front door - it has no address off this machine, and the directory's
	// 0700 is what authenticates it. See internal/control.
	//
	// Not fatal: a bridge that refused to start because the control socket could not be created would
	// take the phone offline to protect a convenience.
	//
	// **It is also the only thing in this binary that can open an enrolment window**, which is the
	// half of internal/enroll's argument that nothing in the repository used to supply: the anonymous
	// branch of the front door is justified by "a window is seconds of the bridge's life and requires
	// a person at the Mac", and this socket's 0600 is what makes the second clause true. The Mac app
	// dials it; nothing else can.
	pairing := &control.Pairing{
		// **What a phone dials, which is not always what this process is bound to.** See
		// [advertised]: the Mac app binds the wildcard and knows the owner's real address, so it
		// passes the second one explicitly; a person running this by hand passes nothing and gets the
		// bound address, which is the truthful value of the two when there is only one.
		//
		// The bound address rather than the --listen argument that produced it, in that case:
		// net.Listen has already returned above, so a failed bind never reaches this line.
		Listening: advertised(advertiseAddr, tcp.Addr().String()),
		// How the phone opens that address, as a HINT: the payload still carries a scheme, and the
		// phone tries TLS first regardless and falls back to plain if the far end speaks plain HTTP.
		// TLS is the answer that works in every real deployment but one, so it is the hint.
		Scheme: enroll.SchemeTLS,
		Window: window,
		Peers:  peers,
		// The parsed leaf, which is also what the enrolment handler returns to a phone. The QR code
		// carries the SHA-256 of its DER, so both ends of pairing are talking about one certificate.
		Certificate: leaf,
		// The handler's own probe rather than a second opinion about what "reachable" means.
		Agterm: handler.AgtermReachable,
	}
	if door, err := control.Listen(ctx, stateDir, handler, pairing); err != nil {
		log.Printf("control socket unavailable: %v", err)
	} else {
		// Closing it no longer removes the file - see SetUnlinkOnClose in internal/control - so this
		// defer cannot delete a socket that a newer instance has bound in the meantime. That is the
		// whole of the restart bug, and the defer is only safe because of the line over there.
		defer door.Close()
		// **"reachable" rather than "listening", and the difference is the bug this line used to
		// hide.** Listen dials the path before returning, so what is claimed here is what a client
		// would find, not merely that a bind succeeded. Those two came apart for an afternoon.
		log.Printf("control socket %s reachable (0600, this machine only)", control.SocketPath(stateDir))
	}

	if err := srv.Serve(ctx, ln); err != nil && !errors.Is(err, net.ErrClosed) {
		return err
	}
	putBackOnExit(handler)
	return nil
}

// putBackOnExit is the half of stop()'s promise that was never kept: "a window this bridge resized
// is put back the way it was found". The listener and the control socket halves are the defers
// above; this is the fit. It matters more since the tall fit than it did before, because a fit
// now also holds a zmx daemon's pty at 500 rows, and a hold that dies with the process leaves the
// pane squeezed with nothing listening for "Undo phone fit" - the next start's restore is the only
// way back, and Quit is the exit every owner takes.
//
// The context this ran under is cancelled by now, so the restore gets a fresh, short one: agterm
// answers in well under this, and a bridge that will not exit because agterm is gone is the worse
// outcome. Through the phone's own off path, so it is one implementation.
func putBackOnExit(handler *api.Handler) {
	if !handler.FitInForce() {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), exitRestoreTimeout)
	defer cancel()
	if err := handler.RestoreFit(ctx); err != nil {
		log.Printf("exit: the fit could not be put back (%v); the next start will try again", err)
		return
	}
	log.Printf("exit: the fit was put back")
}

// exitRestoreTimeout bounds the put-back on exit. One agterm round trip is milliseconds; the
// calibration this can never trigger is the only thing that would take longer.
const exitRestoreTimeout = 5 * time.Second

// identity loads the bridge's own certificate and key from the state directory, minting them on the
// first run.
//
// **Minting here rather than in a separate tool is what makes an argument-only entry point work at
// all.** The certificate is public - it is what the phone pins - and the key never leaves this
// directory, so there is nothing about generating it that needs a person present. A bridge that
// refused to start until somebody ran a provisioning command would make the first run a support
// question, and that command would exist only to write two files this process is already allowed
// to write.
//
// # Two starts at once must not produce a certificate and a key from different mints
//
// Minting is not "check, then write". Two processes given the same empty state directory both see
// no identity, both mint, and both write - and with a plain write the two files are installed
// independently, so the loser can overwrite the winner's key after the winner has already installed
// its certificate. **Both files then exist, the half-pair check passes, and every start after that
// dies with `tls: private key does not match public key`** - which is worse than either half being
// missing, because the recovery is deleting both and re-pairing every phone.
//
// Two properties fix it, and neither is enough alone:
//
//   - **The key is installed by a hard link from a temporary file, and the link IS the lock.** link
//     fails with EEXIST when the target is there, atomically, so exactly one process can install a
//     key. Whoever does owns the mint and goes on to install the certificate; whoever loses adopts
//     the winner's pair and throws away the one it minted. Nothing is ever overwritten.
//
//   - **Both files appear complete or not at all.** A create-then-write leaves a zero-length file
//     visible to any reader in between, and a reader that finds one is not looking at a half-pair,
//     it is looking at a file that will not parse. Content first, install second - link for the
//     key, rename for the certificate - so the only intermediate state anybody can observe is a
//     key with no certificate yet.
//
// That last state is also what a run that CRASHED between the two installs leaves behind, and the
// two cannot be told apart by looking. So they are told apart by waiting: a mint in flight resolves
// in milliseconds, and a crashed one never does. A half pair that outlasts the budget is reported
// rather than repaired, because minting over half of a pair would unpair every phone that pinned
// the certificate.
func identity(stateDir string) (tls.Certificate, error) {
	certPath := filepath.Join(stateDir, certFile)
	keyPath := filepath.Join(stateDir, keyFile)

	own, found, err := loadIdentity(certPath, keyPath)
	if found {
		return own, err
	}
	if errors.Is(err, errHalfPair) {
		return awaitIdentity(certPath, keyPath)
	}
	if err != nil {
		return tls.Certificate{}, err
	}

	// 0700: the directory holds the one secret this process has.
	if err := os.MkdirAll(stateDir, 0o700); err != nil {
		return tls.Certificate{}, fmt.Errorf("state directory: %w", err)
	}

	id, err := pinning.Mint("agterm-remote bridge", identityLifetime)
	if err != nil {
		return tls.Certificate{}, fmt.Errorf("mint bridge identity: %w", err)
	}

	installed, err := installKey(stateDir, keyPath, id.KeyPEM)
	if err != nil {
		return tls.Certificate{}, err
	}
	if !installed {
		// Somebody else got there first. Their certificate is what every phone will pin, so this
		// process adopts it and the identity minted a few lines above is thrown away unused.
		return awaitIdentity(certPath, keyPath)
	}

	// The certificate second, and any failure from here takes the key with it. Leaving the key
	// behind would leave the half pair the check above refuses, and the next start would then wait
	// out the budget and stop, needing a person to delete a file before the bridge would run.
	if err := installFile(stateDir, certPath, id.CertPEM); err != nil {
		_ = os.Remove(keyPath)
		return tls.Certificate{}, fmt.Errorf("install bridge certificate: %w", err)
	}
	log.Printf("minted a bridge identity in %s", stateDir)

	own, err = pinning.LoadIdentity(id)
	if err != nil {
		return own, fmt.Errorf("bridge identity: %w", err)
	}
	return own, nil
}

// onLinkIdentity returns the certificate and key for the on-link hop, minting them if they are not
// there.
//
// **Deliberately simpler than [identity], because it is guarding nothing.** That function races
// carefully with a second process, waits for a half-written pair and refuses to proceed without the
// exact certificate every phone has pinned. None of that applies here: two processes that mint
// different on-link certificates are both perfectly acceptable, since whatever connects validates
// neither. Copying that machinery would imply this file matters as much as that one, which is the
// misreading the wrapper's own comment exists to prevent.
//
// Same twenty years as the identity, for the same reason: an expiry buys nothing here and guarantees
// a day the owner's pairing stops working while they are away from the machine that could fix it.
func onLinkIdentity(stateDir string) (certPath, keyPath string, err error) {
	certPath = filepath.Join(stateDir, onLinkCertFile)
	keyPath = filepath.Join(stateDir, onLinkKeyFile)
	if _, err := os.Stat(certPath); err == nil {
		if _, err := os.Stat(keyPath); err == nil {
			return certPath, keyPath, nil
		}
	}
	if err := os.MkdirAll(stateDir, 0o700); err != nil {
		return "", "", fmt.Errorf("state directory: %w", err)
	}
	id, err := pinning.Mint("agterm-remote on-link", identityLifetime)
	if err != nil {
		return "", "", fmt.Errorf("mint the on-link certificate: %w", err)
	}
	// The key first and at 0600, matching the identity's ordering and mode. It protects nothing that
	// matters and is written that way anyway: a key readable by anything on the machine is a habit
	// worth not having.
	if err := os.WriteFile(keyPath, id.KeyPEM, 0o600); err != nil {
		return "", "", fmt.Errorf("install the on-link key: %w", err)
	}
	if err := os.WriteFile(certPath, id.CertPEM, 0o600); err != nil {
		_ = os.Remove(keyPath)
		return "", "", fmt.Errorf("install the on-link certificate: %w", err)
	}
	log.Printf("minted an on-link certificate in %s", stateDir)
	return certPath, keyPath, nil
}

// errHalfPair is one of the two files without the other. Its own error because the caller has to
// tell it from an unreadable directory: this one is worth waiting on, and that one is not.
var errHalfPair = errors.New("one half of the identity is missing")

// loadIdentity reads the pair if it is there.
//
// The three outcomes are distinct on purpose. Both files present is an identity; neither is a
// bridge that has never run, and found is false so the caller mints; exactly one is errHalfPair,
// which the caller must not paper over. Collapsing the last into the second is what would let a
// crashed run's leftover key be silently replaced, taking every paired phone with it.
func loadIdentity(certPath, keyPath string) (own tls.Certificate, found bool, err error) {
	certPEM, certErr := os.ReadFile(certPath)
	keyPEM, keyErr := os.ReadFile(keyPath)
	switch {
	case certErr == nil && keyErr == nil:
		own, err := pinning.LoadIdentity(pinning.Identity{CertPEM: certPEM, KeyPEM: keyPEM})
		if err != nil {
			return own, true, fmt.Errorf("bridge identity: %w", err)
		}
		return own, true, nil
	case errors.Is(certErr, fs.ErrNotExist) && errors.Is(keyErr, fs.ErrNotExist):
		return tls.Certificate{}, false, nil
	case errors.Is(keyErr, fs.ErrNotExist):
		// The CERTIFICATE survived. This is the dangerous direction: that certificate may be the one
		// a phone pinned, and there is no way from here to tell whether any phone did. Deleting it
		// and starting over is what unpairs them, so the message says so and offers nothing else.
		return tls.Certificate{}, false, fmt.Errorf(
			"bridge identity: %s is there and %s is not; a new identity cannot be minted over a "+
				"surviving certificate, because deleting that certificate unpairs every phone that "+
				"pinned it. Restore the key, or unpair and re-pair deliberately: %w",
			certFile, keyFile, errHalfPair)
	case errors.Is(certErr, fs.ErrNotExist):
		// The KEY survived, and this is the state a mint that crashed between installing the key and
		// installing the certificate routinely leaves. **No certificate was ever published, so
		// nothing pinned it and nothing is unpaired by deleting the key** - which is the whole
		// recovery. Saying "this would unpair every phone" here, as one shared message used to,
		// pointed the owner away from the only safe move in the common case.
		return tls.Certificate{}, false, fmt.Errorf(
			"bridge identity: %s is there and %s is not, which is what a mint interrupted partway "+
				"leaves behind; no certificate was published, so deleting %s unpairs nobody and the "+
				"next start mints a fresh pair: %w",
			keyFile, certFile, keyFile, errHalfPair)
	default:
		return tls.Certificate{}, false, fmt.Errorf("bridge identity: %w", errors.Join(certErr, keyErr))
	}
}

// awaitIdentity waits for the process that won the key to finish installing its certificate.
//
// The half-pair error is not an answer here, and that is the whole reason this is a loop rather
// than one more read: between the winner installing the key and installing the certificate there is
// a window in which exactly one file exists, and reporting that as a fault would turn a race this
// design has already handled into a failed start. It is only a fault once the winner has plainly
// stopped, which is what the budget decides - and then the error the caller gets is the half-pair
// one, naming both files and what deleting the survivor would cost.
func awaitIdentity(certPath, keyPath string) (tls.Certificate, error) {
	deadline := time.Now().Add(identityWaitBudget)
	for {
		own, found, err := loadIdentity(certPath, keyPath)
		if found {
			return own, err
		}
		if err != nil && !errors.Is(err, errHalfPair) {
			return tls.Certificate{}, err
		}
		if time.Now().After(deadline) {
			if err == nil {
				err = errors.New("the identity that was being written is not there")
			}
			return tls.Certificate{}, err
		}
		time.Sleep(identityWaitStep)
	}
}

// installKey writes the key to a temporary file and hard-links it into place, reporting whether
// this process was the one that got there.
//
// link rather than rename: rename REPLACES, which is exactly the overwrite this must not do, while
// link refuses when the target exists and refuses atomically. That refusal is the whole
// coordination mechanism - there is no lock file to go stale, because the thing being locked is the
// thing being created.
func installKey(dir, keyPath string, pem []byte) (bool, error) {
	tmp, err := writeTemp(dir, keyFile, pem)
	if err != nil {
		return false, fmt.Errorf("write bridge key: %w", err)
	}
	defer func() { _ = os.Remove(tmp) }()

	if err := os.Link(tmp, keyPath); err != nil {
		if errors.Is(err, fs.ErrExist) {
			return false, nil
		}
		return false, fmt.Errorf("install bridge key: %w", err)
	}
	return true, nil
}

// installFile writes content to a temporary file in the same directory and renames it over path, so
// no reader ever sees a partial one. Same directory because a rename across filesystems is a copy.
func installFile(dir, path string, content []byte) error {
	tmp, err := writeTemp(dir, filepath.Base(path), content)
	if err != nil {
		return err
	}
	defer func() { _ = os.Remove(tmp) }()
	return os.Rename(tmp, path)
}

// writeTemp writes content to a new file in dir at 0600 and returns its name.
//
// The chmod does not close a window. CreateTemp already asks for 0600 and a umask can only REMOVE
// bits, so nothing here is ever more permissive than that, even for an instant - the earlier note
// claiming this stopped the file being briefly readable was wrong about what a umask does. What it
// actually does is put back the bits a restrictive umask stripped: under `umask 0377` the file
// arrives 0400, and this process could then neither write the key into it nor, on a later start,
// read it back. The mode is the one this file is meant to have, asserted rather than inherited.
func writeTemp(dir, prefix string, content []byte) (string, error) {
	f, err := os.CreateTemp(dir, prefix+".tmp-*")
	if err != nil {
		return "", err
	}
	if err := f.Chmod(0o600); err != nil {
		_ = f.Close()
		_ = os.Remove(f.Name())
		return "", err
	}
	if _, err := f.Write(content); err != nil {
		_ = f.Close()
		_ = os.Remove(f.Name())
		return "", err
	}
	// Before the install, not after: a link or a rename that lands ahead of the data it points at is
	// the tearing both were chosen to prevent.
	if err := f.Sync(); err != nil {
		_ = f.Close()
		_ = os.Remove(f.Name())
		return "", err
	}
	if err := f.Close(); err != nil {
		_ = os.Remove(f.Name())
		return "", err
	}
	return f.Name(), nil
}

// leafOf is the parsed certificate behind this bridge's own identity.
//
// Enrolment needs it: the phone arrived holding a fingerprint off the QR code, and what it has to pin
// is the bytes. tls.X509KeyPair has populated Leaf since Go 1.23, and this parses Certificate[0]
// anyway when it has not - the leaf is a nil-able field on a value assembled several functions away,
// and the cost of trusting it is a nil dereference on the one path that only ever runs while somebody
// is standing at their Mac trying to pair.
func leafOf(own tls.Certificate) (*x509.Certificate, error) {
	if own.Leaf != nil {
		return own.Leaf, nil
	}
	if len(own.Certificate) == 0 {
		return nil, errors.New("bridge identity: it carries no certificate")
	}
	cert, err := x509.ParseCertificate(own.Certificate[0])
	if err != nil {
		return nil, fmt.Errorf("bridge certificate: %w", err)
	}
	return cert, nil
}

// pairedPhone is called after a phone has been pinned, and it is where the Mac app's menu gets told.
//
// One line, and deliberately a line that names nobody. **No fingerprint and no name**, for the same
// reason the startup banner reports a count rather than an identity: a fingerprint identifies the
// owner's phone, a name is a string that phone chose, and this log is a file that anything able to
// read the disk can read. The count the owner actually wants is one line away with `paired phones`.
//
// The Mac app learns about this over the control socket rather than from here - it is the process that
// opened the window and it is watching for the answer - so this callback exists to be that seam
// rather than to carry the news itself.
func pairedPhone(trust.Peer) {
	log.Print("a phone enrolled and is now the paired phone")
}
