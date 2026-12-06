package main

import (
	"context"
	"crypto/tls"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"strings"
	"text/tabwriter"
	"time"

	"github.com/isachivka/agterm-remote/bridge/internal/agentdoor"
	"github.com/isachivka/agterm-remote/bridge/internal/agentkey"
	"github.com/isachivka/agterm-remote/bridge/internal/agterm"
	"github.com/isachivka/agterm-remote/bridge/internal/api"
	"github.com/isachivka/agterm-remote/bridge/internal/hop"
)

// agentDoorVersion is what the door reports as its server version. It names the tool set, not the
// build: a client that cares which tools exist reads tools/list.
const agentDoorVersion = "agent-door-1"

// serveAgentDoor binds the agent door and serves it until the returned stop is called.
//
// The port goes through internal/hop like the phone's does, so a TLS-terminating proxy that insists
// on HTTPS to its backend and a client on the LAN speaking plain HTTP are both answered. The
// certificate authenticates nothing; the key does.
func serveAgentDoor(addr, allowSpec, stateDir string, client *agterm.Client, handler *api.Handler, hopTLS *tls.Config) (func(), error) {
	if err := agentdoor.CheckBind(addr); err != nil {
		return nil, err
	}
	allow, err := agentdoor.ParseAllow(allowSpec)
	if err != nil {
		return nil, err
	}
	keys := agentkey.Open(stateDir)
	door := agentdoor.New(keys, client, handler, stateDir, agentDoorVersion)
	door.SetAllow(allow)

	tcp, err := net.Listen("tcp", addr)
	if err != nil {
		return nil, fmt.Errorf("agent door: listen: %w", err)
	}
	ln := hop.Listen(tcp, hopTLS)
	srv := &http.Server{
		Handler:           door,
		ReadHeaderTimeout: 10 * time.Second,
		ReadTimeout:       30 * time.Second,
		// A start_agent call waits for the agent to come up; the door bounds the call itself.
		WriteTimeout:   2 * time.Minute,
		IdleTimeout:    2 * time.Minute,
		MaxHeaderBytes: 16 << 10,
		// No per-connection error lines: an anonymous caller must not be able to write to the log.
		ErrorLog: log.New(io.Discard, "", 0),
	}
	go func() {
		if err := srv.Serve(ln); err != nil && !errors.Is(err, http.ErrServerClosed) && !errors.Is(err, net.ErrClosed) {
			log.Printf("agent door: %v", err)
		}
	}()

	listed, err := keys.List()
	if err != nil {
		log.Printf("agent door: listening on %s, but the key file cannot be read (%v): no key will be accepted", tcp.Addr(), err)
	} else {
		log.Printf("agent door: listening on %s (MCP at %s), %d key(s), sources %v", tcp.Addr(), agentdoor.Path, len(listed), allow)
	}
	return func() {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		_ = srv.Shutdown(ctx)
		_ = ln.Close()
		door.Flush()
	}, nil
}

// agentKeyCommand is `agterm-remote-bridge agent-key add|list|revoke`, run by the owner on this Mac.
//
// It edits the key file in the state directory and nothing else. The running bridge reads that file
// on every request, so neither an add nor a revoke needs a restart.
func agentKeyCommand(args []string, stdout, stderr io.Writer) int {
	usage := func() int {
		fmt.Fprintln(stderr, "usage:")
		fmt.Fprintln(stderr, "  agent-key add <name> --state-dir DIR [--scope own|all] [--cwd-root DIR] [--agent-command CMD] [--workspace NAME]")
		fmt.Fprintln(stderr, "  agent-key list --state-dir DIR")
		fmt.Fprintln(stderr, "  agent-key revoke <name> --state-dir DIR")
		return 2
	}
	if len(args) == 0 {
		return usage()
	}
	verb, rest := args[0], args[1:]
	// The name may come before the flags, which is how a person types it; flag stops at the first
	// non-flag argument, so it is taken off first.
	name := ""
	if len(rest) > 0 && !strings.HasPrefix(rest[0], "-") {
		name, rest = rest[0], rest[1:]
	}

	fs := flag.NewFlagSet("agent-key "+verb, flag.ContinueOnError)
	fs.SetOutput(stderr)
	stateDir := fs.String("state-dir", "", "the bridge's state directory (required)")
	scope := fs.String("scope", agentkey.ScopeOwn, "own: only sessions this key creates; all: also read and type into every session")
	cwdRoot := fs.String("cwd-root", "", "directories the key may start sessions in must be inside this one (default: your home directory)")
	agentCommand := fs.String("agent-command", agentkey.DefaultAgentCommand, "what start_agent runs, in a login shell")
	workspace := fs.String("workspace", "", "agterm workspace the key's sessions are filed under (default: the key name)")
	if err := fs.Parse(rest); err != nil {
		return 2
	}
	if *stateDir == "" {
		fmt.Fprintln(stderr, "agent-key needs --state-dir")
		return 2
	}
	store := agentkey.Open(*stateDir)

	switch verb {
	case "add":
		if name == "" {
			return usage()
		}
		root := *cwdRoot
		if root == "" {
			home, err := os.UserHomeDir()
			if err != nil {
				fmt.Fprintln(stderr, err)
				return 1
			}
			root = home
		}
		ws := *workspace
		if ws == "" {
			ws = name
		}
		plain, key, err := store.Add(name, agentkey.Options{
			Scope: *scope, CwdRoot: root, AgentCommand: *agentCommand, Workspace: ws,
		}, time.Now())
		if err != nil {
			fmt.Fprintln(stderr, err)
			return 1
		}
		fmt.Fprintf(stderr, "issued key %q (scope %s, cwd root %s, agent %q, workspace %q)\n",
			key.Name, key.Scope, key.CwdRoot, key.AgentCommand, key.Workspace)
		fmt.Fprintln(stderr, "the key is printed once, below; it is stored only as a hash:")
		fmt.Fprintln(stdout, plain)
		return 0
	case "list":
		keys, err := store.List()
		if err != nil {
			fmt.Fprintln(stderr, err)
			return 1
		}
		tw := tabwriter.NewWriter(stdout, 0, 4, 2, ' ', 0)
		fmt.Fprintln(tw, "NAME\tSCOPE\tCREATED\tCWD ROOT\tAGENT\tWORKSPACE")
		for _, k := range keys {
			fmt.Fprintf(tw, "%s\t%s\t%s\t%s\t%s\t%s\n", k.Name, k.Scope, k.Created.Format(time.RFC3339), k.CwdRoot, k.AgentCommand, k.Workspace)
		}
		_ = tw.Flush()
		return 0
	case "revoke":
		if name == "" {
			return usage()
		}
		if err := store.Revoke(name); err != nil {
			fmt.Fprintln(stderr, err)
			return 1
		}
		fmt.Fprintf(stderr, "revoked %q; the next request carrying it is refused\n", name)
		return 0
	default:
		return usage()
	}
}
