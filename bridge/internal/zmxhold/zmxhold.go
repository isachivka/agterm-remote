// Package zmxhold is a client of one zmx daemon that exists to hold the pty at a size.
//
// # Why a second client, and why it has to be a client at all
//
// The pane's height cannot come from agterm: `window.resize` is clamped to the screen's visible
// frame, so a window tall enough for five hundred rows is not a window macOS will give us. The zmx
// daemon behind a Live pane has no such limit. Its pty is sized by whichever client is its LEADER,
// and leadership is not agterm's by right - it belongs to the last client that typed. A second client
// that types nothing of consequence and then states a size is therefore enough, and the daemon does
// the rest: Claude Code sees a 500-row terminal and renders five hundred rows.
//
// The desktop pane shows the same stream squeezed into its own viewport while this is on. The owner
// accepted that; the palette command "Undo phone fit" is the way out, and Release is what it calls.
//
// # The protocol, as the daemon at rev fb1b6b6 speaks it
//
// zmx 1.x keeps the messages and the leadership rules below but lays the header out differently;
// see [Protocol] for which daemon reads which, and [frame] for the two layouts.
//
// A frame is an EIGHT-byte header followed by the payload: the tag (u8), the payload length as a
// little-endian u32, and three bytes of padding sent as zero. Eight and not five because zmx declares
// the header as a packed struct, which Zig sizes as its u40 backing integer - see [frame], and the
// daemon this once killed by sending five. A size is four little-endian u16 (rows, cols, xpixel,
// ypixel), and it is sent TWICE on
// every Init and Resize: the 8-byte form and then the 4-byte legacy form, exactly as zmx's own attach
// does, because a daemon drops the length it does not expect and processes the other once.
//
// Leadership, from `handleInit`, `handleInput` and `handleResize` in the daemon's loop.zig:
//
//   - Init from a client when there is no leader makes that client leader and applies its size; a
//     follower's Init applies nothing. That asymmetry is what [Restore] relies on.
//   - Input that the daemon classifies as "user input" makes the sender leader and is forwarded to
//     the pty. On becoming leader the daemon sends that client a Resize with an EMPTY payload, which
//     means "tell me your size", and expects a Resize back.
//   - Resize from a follower is ignored. Detach closes the client and clears the leader if it was one.
//
// # The claim input, and why nothing else is safe
//
// [ClaimInput] is an empty bracketed paste: the paste-start and paste-end markers with nothing
// between. The daemon's classifier reads a CSI ending in `~` as user input, so it hands us
// leadership; Claude Code, zsh and vim all read an empty paste as nothing at all. Every other byte
// that would count as input is a keystroke, and a keystroke lands in whatever program the owner
// left in that pane. Use exactly this; do not "improve" it.
package zmxhold

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"sync"
	"time"
)

// The daemon's message tags. Only the ones this client sends or reacts to are named; anything else
// that arrives is drained and ignored, which is what the daemon does with tags it does not know.
const (
	tagInput  byte = 0
	tagOutput byte = 1
	tagResize byte = 2
	tagDetach byte = 3
	tagInfo   byte = 6
	tagInit   byte = 7
	// agterm's own additions to zmx, in the daemons it does not call outdated: a managed client
	// is told its role, and leads only by asking to.
	tagRole   byte = 23
	tagManage byte = 26
)

// ClaimInput is the one byte sequence this package ever puts on a pty. See the package comment.
const ClaimInput = "\x1b[200~\x1b[201~"

// Protocol is the wire format a daemon reads. Which one a daemon speaks is fixed when it starts and
// does not change: agterm 0.45.0 ships zmx 1.0.1, and every daemon started before agterm was updated
// keeps running the old zmx until its pane is closed. agterm reports those as `outdated`, but not
// only those: the word means "started before the last change of the bundled zmx build", and since
// agterm 0.51 it covers 1.0.1 daemons too. So an outdated daemon is asked: see [Detect].
//
// **The two are not compatible, and neither says so.** zmx 1.0.1 froze its IPC header as an extern
// struct - tag (u8), protocol_version (u8, = 1), two reserved bytes, then the length (u32) - and a
// 1.0.1 daemon that reads any other version byte clears its whole receive buffer without a word. A
// hold that framed for the old daemon was therefore dropped in full by every new one: input from the
// phone vanished while the bridge reported it typed. In the other direction a new header read by an
// old daemon is a wrong length. So the format is always known before anything is sent, never guessed.
type Protocol uint8

const (
	// ProtocolLegacy is zmx before 1.0 (rev fb1b6b6): a packed u8 tag and u32 length, padded to 8.
	// The zero value, so a record saved before the protocol was recorded reads as the format the
	// bridge used when it wrote that record.
	ProtocolLegacy Protocol = 0
	// ProtocolV1 is zmx 1.x: tag, version 1, two zero bytes, u32 length.
	ProtocolV1 Protocol = 1
)

// Size is a terminal size in cells. Pixel sizes are always sent as zero, as zmx's own attach does
// when the terminal reports none.
type Size struct{ Rows, Cols int }

// valid refuses what the wire cannot carry and what no terminal can be. A zero row count would be
// sent as a real size and the daemon would resize the pty to it.
func (s Size) valid() error {
	if s.Rows <= 0 || s.Cols <= 0 || s.Rows > 0xFFFF || s.Cols > 0xFFFF {
		return fmt.Errorf("a terminal cannot be %d rows by %d columns", s.Rows, s.Cols)
	}
	return nil
}

// detectTimeout is how long Detect waits for each answer. A live daemon answers in milliseconds.
const detectTimeout = time.Second

// Detect asks the daemon which wire format it reads, by sending Info - the question `zmx list` asks
// every daemon - in one format and then, on a connection of its own, in the other. A daemon leaves
// the format it does not read unanswered. Nothing reaches the pty and no lead changes hands.
func Detect(ctx context.Context, socketPath string) (Protocol, error) {
	var err error
	for _, proto := range []Protocol{ProtocolV1, ProtocolLegacy} {
		if err = askInfo(ctx, socketPath, proto); err == nil {
			return proto, nil
		}
	}
	return 0, err
}

func askInfo(ctx context.Context, socketPath string, proto Protocol) error {
	var d net.Dialer
	conn, err := d.DialContext(ctx, "unix", socketPath)
	if err != nil {
		return daemonErr(err)
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(detectTimeout))
	if _, err := conn.Write(frame(proto, tagInfo, nil)); err != nil {
		return daemonErr(err)
	}
	// The daemon broadcasts output to every client, so the answer may not be the first frame.
	header := make([]byte, headerLen)
	for {
		if _, err := io.ReadFull(conn, header); err != nil {
			return daemonErr(err)
		}
		if proto == ProtocolV1 && (header[1] != v1Version || header[2] != 0 || header[3] != 0) {
			return errors.New("zmx daemon: answered in another format")
		}
		if header[0] == tagInfo {
			return nil
		}
		if _, err := io.CopyN(io.Discard, conn, int64(payloadLen(proto, header))); err != nil {
			return daemonErr(err)
		}
	}
}

// writeTimeout bounds one write to the daemon. The daemon reads its socket in its poll loop, so a
// write that does not complete in this long is a daemon that has stopped, not a slow one.
const writeTimeout = 5 * time.Second

// drainTimeout is how long Release and Restore wait for the daemon to close the connection after a
// Detach. The daemon does close it - that is what Detach means - so this is a ceiling for a daemon
// that has died mid-conversation, not a duration anything depends on.
const drainTimeout = 2 * time.Second

// Hold is a live connection holding one daemon's pty at a size.
type Hold struct {
	conn  net.Conn
	proto Protocol
	// wmu serialises writes: the caller's and the reader goroutine's, which answers the daemon's
	// size question by itself. Two frames interleaved on the wire would be one corrupt frame.
	wmu sync.Mutex

	mu     sync.Mutex
	held   Size
	closed bool

	// done is closed when the reader goroutine stops, and readErr says why.
	done    chan struct{}
	readErr error

	// led and lost are a managed hold's role, as the daemon states it: led closes when it is first
	// told it leads, lost when it is told somebody else does. Nil for a hold that is not managed.
	led, lost chan struct{}
}

// ErrNotLed means the daemon took the connection and never said it leads.
var ErrNotLed = errors.New("zmx daemon: the lead was not granted")

// leadTimeout is how long OpenManaged waits for the daemon to state the role. The daemon answers in
// the turn that reads Init, so this is a ceiling for one that has stopped.
const leadTimeout = 3 * time.Second

// OpenManaged takes the lead at size and returns once the daemon has CONFIRMED it.
//
// Open infers leadership from a write that succeeded, which is enough to size a pty and not enough
// to tell agterm that its page may leave the Mac. This one is told, both ways: [Hold.Lost] closes when
// the owner takes the pane back. It puts nothing on the pty, not even [ClaimInput].
//
// Only for a daemon of the zmx agterm ships today. An older one does not know the message, so the
// role would never come.
func OpenManaged(ctx context.Context, socketPath string, size Size) (*Hold, error) {
	if err := size.valid(); err != nil {
		return nil, err
	}
	var d net.Dialer
	conn, err := d.DialContext(ctx, "unix", socketPath)
	if err != nil {
		return nil, daemonErr(err)
	}
	h := &Hold{conn: conn, proto: ProtocolV1, held: size, done: make(chan struct{}),
		led: make(chan struct{}), lost: make(chan struct{})}
	go h.read()
	const claimOnInit = 1
	if err := h.write(append(frame(h.proto, tagManage, []byte{claimOnInit}), sizeFrames(h.proto, tagInit, size)...)); err != nil {
		_ = h.Close()
		return nil, err
	}
	select {
	case <-h.led:
		return h, nil
	case <-h.done:
		err = h.Err()
	case <-ctx.Done():
		err = ctx.Err()
	case <-time.After(leadTimeout):
		err = ErrNotLed
	}
	_ = h.Close()
	return nil, err
}

// Lost closes when the daemon says another client leads, or the connection ends. Nil, so never ready,
// for a hold from Open.
func (h *Hold) Lost() <-chan struct{} { return h.lost }

// noteRole applies a role change: a little-endian u32 generation, then the role. Run by the reader
// alone, which is why the channels are closed without a lock.
func (h *Hold) noteRole(payload []byte) {
	if h.led == nil || len(payload) < 5 {
		return
	}
	const leader = 1
	switch {
	case payload[4] == leader && !isClosed(h.led):
		close(h.led)
	case payload[4] != leader && isClosed(h.led) && !isClosed(h.lost):
		close(h.lost)
	}
}

func isClosed(c chan struct{}) bool {
	select {
	case <-c:
		return true
	default:
		return false
	}
}

// Open connects to the daemon at socketPath, introduces this client with Init(size), and claims
// leadership at that size. The connection stays open: the daemon asks its leader for a size whenever
// leadership changes hands, and the reader goroutine answers with the held size for as long as this
// Hold lives.
func Open(ctx context.Context, socketPath string, proto Protocol, size Size) (*Hold, error) {
	if err := size.valid(); err != nil {
		return nil, err
	}
	var d net.Dialer
	conn, err := d.DialContext(ctx, "unix", socketPath)
	if err != nil {
		return nil, daemonErr(err)
	}
	h := &Hold{conn: conn, proto: proto, held: size, done: make(chan struct{})}
	go h.read()

	// Init first, as every client does: it registers this connection as a terminal. When nobody
	// leads, this alone makes us leader and applies the size; when agterm leads, it applies nothing
	// and the Claim below does the work.
	if err := h.write(sizeFrames(h.proto, tagInit, size)); err != nil {
		_ = h.Close()
		return nil, err
	}
	if err := h.Claim(size); err != nil {
		_ = h.Close()
		return nil, err
	}
	return h, nil
}

// Claim takes leadership and states a size: Input(ClaimInput), then Resize(size). The size is
// remembered so the reader can restate it when the daemon asks.
//
// Called again on a live Hold when the pty has been seen at another size - the owner typed on the
// Mac, agterm became leader and its size was applied - or when the fit's column count changed.
func (h *Hold) Claim(size Size) error {
	if err := size.valid(); err != nil {
		return err
	}
	h.mu.Lock()
	h.held = size
	h.mu.Unlock()
	// The size is recorded BEFORE the claim goes out: the daemon's "tell me your size" can arrive
	// the instant it reads the Input, and the reader must answer with this size and not the last.
	if err := h.write(frame(h.proto, tagInput, []byte(ClaimInput))); err != nil {
		return err
	}
	return h.write(sizeFrames(h.proto, tagResize, size))
}

// Type puts input on the pty through this connection.
//
// **Why the bridge types through its own client while it holds a pane.** The daemon forwards a
// non-leader's input only when its classifier calls it user input, and that classifier reads bytes
// through a VT parser that never yields "print" for a UTF-8 lead byte: a follower typing nothing but
// Cyrillic is dropped on the floor, silently, while "z" and then the same Cyrillic goes through. While
// this Hold leads, agterm's own client is that follower - so text the phone sends through agterm
// vanished exactly when it was not ASCII. Input from the LEADER is never classified, and this Hold is
// the leader for as long as it is not typed over on the Mac. A side effect worth having: the pty is
// not resized twice for every line the phone sends, because agterm never becomes leader for it.
//
// **The claim input goes in front only when the input could not claim leadership by itself, and
// then as a write of its own.** If the Mac typed in between, this Hold is a follower again and its
// input is classified like anyone's: Enter, ASCII text, CSI keys pass on their own; pure non-ASCII
// text, Backspace (DEL), Escape, control keys and unmodified arrows do not, and those get the empty
// paste ahead of them. Ahead in a SEPARATE write, with a pause: sent in one chunk with the key, the
// program reads "empty paste, then a carriage return" as one paste event and the Enter never lands -
// which is how the first version of this lost the owner's Enter.
func (h *Hold) Type(input []byte) error {
	if len(input) == 0 {
		return nil
	}
	if !ClaimsLeadership(input) {
		if err := h.write(frame(h.proto, tagInput, []byte(ClaimInput))); err != nil {
			return err
		}
		time.Sleep(ClaimSettle)
	}
	return h.write(frame(h.proto, tagInput, input))
}

// ClaimSettle is the pause between the claim input and the input it clears the way for.
//
// **A guess, and named as one.** What the split needs is for the program on the far end of the pty
// to READ between the two writes: two writes still unread arrive in one read, and one read holding
// "empty paste, then a key" is the paste that swallows the key. Nothing on this side can observe
// that read - the daemon does not report it, the pty does not - so this is not the mechanism the
// house rule asks for (resize.go: "it observes the thing it is waiting for"); it is the smallest
// interval that reliably separated the two on the machine this was written on, with a margin. The
// claim also goes out whenever the input could not claim by itself, whether or not this Hold still
// leads - it cannot know - so the pause is paid on every Backspace and Escape from the phone, and
// the failure it leaves open needs the program to have been busy for longer than this.
const ClaimSettle = 40 * time.Millisecond

// ClaimsLeadership reports whether the daemon's classifier would call `input` user input - the
// condition under which a non-leader's input is forwarded and makes it leader. Mirrors zmx's
// util.isUserInput at rev fb1b6b6: any printable ASCII, CR, LF, Tab or BS (0x08 - not DEL), a CSI
// ending in `u` or `~`, or a CSI ending in A-D with more than one parameter. Conservative where zmx
// is not obviously so: bytes above 0x7F are counted as NOT passing, which is the whole finding.
func ClaimsLeadership(input []byte) bool {
	for i := 0; i < len(input); i++ {
		c := input[i]
		switch {
		case c >= 0x20 && c <= 0x7e:
			return true
		case c == '\r' || c == '\n' || c == '\t' || c == 0x08:
			return true
		case c == 0x1b && i+1 < len(input) && input[i+1] == '[':
			// A CSI: an optional private marker, parameters, then the final byte.
			j := i + 2
			params := 0
			for j < len(input) && (input[j] == '<' || input[j] == '=' || input[j] == '>' || input[j] == '?') {
				j++
			}
			for j < len(input) && (input[j] >= '0' && input[j] <= '9' || input[j] == ';' || input[j] == ':') {
				if input[j] == ';' {
					params++
				}
				j++
			}
			if j >= len(input) {
				return false
			}
			final := input[j]
			if final == 'u' || final == '~' {
				return true
			}
			if final >= 'A' && final <= 'D' && params >= 1 {
				return true
			}
			// A mouse report or a focus event ends the question the way zmx ends it: not user input.
			if final == 'M' || final == 'I' || final == 'O' {
				return false
			}
			i = j
		}
	}
	return false
}

// Held is the size this Hold last claimed.
func (h *Hold) Held() Size {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.held
}

// Release puts the pty back to original and lets go: Resize(original), then Detach, then the
// connection is closed. Detach clears the leader, so agterm's own client can take the pty back the
// next time the owner types, at agterm's size.
//
// If agterm has already taken leadership back, the Resize is ignored by the daemon - and rightly,
// because agterm's size is then the one in force. Either way the pty ends at a size somebody at the
// Mac chose.
func (h *Hold) Release(original Size) error {
	if err := original.valid(); err != nil {
		return err
	}
	// The reader may still owe the daemon an answer to "tell me your size" - the question is queued
	// behind the snapshot Init provokes, and the reader can reach it at any moment. So the answer it
	// would give is switched to the original BEFORE anything goes out, and the Resize and the Detach
	// leave in ONE write, under one hold of the write lock: with two, the reader's answer could land
	// between them and the stream would read Resize(original), Resize(tall), Detach - a pty left tall
	// by a release that reported success.
	h.mu.Lock()
	h.held = original
	h.mu.Unlock()
	err := h.write(append(sizeFrames(h.proto, tagResize, original), frame(h.proto, tagDetach, nil)...))
	// The daemon closes a detached client. Waiting for that, briefly, is what makes "released" mean
	// the daemon has read the frames rather than that they left this process.
	select {
	case <-h.done:
	case <-time.After(drainTimeout):
	}
	if cerr := h.Close(); err == nil {
		err = cerr
	}
	return err
}

// Close drops the connection without restating anything. The daemon clears the leader when the
// socket goes, so the pty keeps its last size until agterm or another client states one.
func (h *Hold) Close() error {
	h.mu.Lock()
	if h.closed {
		h.mu.Unlock()
		return nil
	}
	h.closed = true
	h.mu.Unlock()
	err := h.conn.Close()
	<-h.done
	return err
}

// Restore is the one-shot form of Release for a bridge that holds no live connection - it restarted
// while a fit was in force, and the connection that held the pty died with the old process.
//
// It is Init(original) then Detach. Init makes this client leader ONLY when nobody is, which is
// exactly the state a dead hold leaves behind: the daemon cleared the leader when our socket went,
// and agterm's client does not take it back until the owner types. So the size is applied when it
// should be and ignored when agterm has already moved on, with nothing to decide here.
func Restore(ctx context.Context, socketPath string, proto Protocol, original Size) error {
	if err := original.valid(); err != nil {
		return err
	}
	var d net.Dialer
	conn, err := d.DialContext(ctx, "unix", socketPath)
	if err != nil {
		return daemonErr(err)
	}
	defer conn.Close()

	_ = conn.SetWriteDeadline(time.Now().Add(writeTimeout))
	if _, err := conn.Write(sizeFrames(proto, tagInit, original)); err != nil {
		return daemonErr(err)
	}
	if _, err := conn.Write(frame(proto, tagDetach, nil)); err != nil {
		return daemonErr(err)
	}
	// Drain until the daemon closes us, so the frames are known to have been read. A daemon that
	// never does is one that has died, and the pty it owned died with it.
	deadline := time.Now().Add(drainTimeout)
	if dl, ok := ctx.Deadline(); ok && dl.Before(deadline) {
		deadline = dl
	}
	_ = conn.SetReadDeadline(deadline)
	_, _ = io.Copy(io.Discard, conn)
	return nil
}

// write sends one or more frames as a single write under the write lock.
func (h *Hold) write(frames []byte) error {
	h.wmu.Lock()
	defer h.wmu.Unlock()
	_ = h.conn.SetWriteDeadline(time.Now().Add(writeTimeout))
	if _, err := h.conn.Write(frames); err != nil {
		return daemonErr(err)
	}
	return nil
}

// read drains everything the daemon sends and answers its one question.
//
// Output is broadcast to every client, and a client that Inits after the daemon has had one before
// is sent a snapshot of the whole terminal - megabytes, for a long scrollback. None of it is wanted
// here, and none of it may be left unread: a socket buffer that fills stalls the daemon's write to
// us, and the daemon's loop is single-threaded.
func (h *Hold) read() {
	defer close(h.done)
	// A daemon that is gone has no leader either.
	defer func() {
		if h.led != nil && isClosed(h.led) && !isClosed(h.lost) {
			close(h.lost)
		}
	}()
	header := make([]byte, headerLen)
	for {
		if _, err := io.ReadFull(h.conn, header); err != nil {
			h.readErr = daemonErr(err)
			return
		}
		tag, n := header[0], int64(payloadLen(h.proto, header))
		if tag == tagRole && n <= 64 {
			payload := make([]byte, n)
			if _, err := io.ReadFull(h.conn, payload); err != nil {
				h.readErr = daemonErr(err)
				return
			}
			h.noteRole(payload)
			continue
		}
		if n > 0 {
			if _, err := io.CopyN(io.Discard, h.conn, n); err != nil {
				h.readErr = daemonErr(err)
				return
			}
			continue
		}
		if tag == tagResize {
			// "Tell me your size": the daemon just made us leader. The answer is what was claimed,
			// which is the whole reason the size is remembered.
			if err := h.write(sizeFrames(h.proto, tagResize, h.Held())); err != nil {
				h.readErr = daemonErr(err)
				return
			}
		}
	}
}

// Err reports why the reader stopped, once it has: the daemon closed the connection, or a write
// failed. Nil while the connection is live.
func (h *Hold) Err() error {
	select {
	case <-h.done:
		if h.readErr == nil {
			return errors.New("zmx daemon: connection closed")
		}
		return h.readErr
	default:
		return nil
	}
}

// daemonErr is every error this package returns about the daemon, and it carries no address.
//
// A net.OpError renders as `dial unix /the/socket/dir/agterm-<name>: connect: ...`: the socket
// path, which names the daemon and is enough to dial the owner's pty from. The callers log these
// with `%v`, and their log has a rule against exactly that. So the operation and the underlying
// error are kept and the address is dropped - nothing in a log needs it, and the bridge itself
// already knows which daemon it was talking to.
func daemonErr(err error) error {
	var op *net.OpError
	if errors.As(err, &op) && op.Err != nil {
		return fmt.Errorf("zmx daemon: %s: %w", op.Op, op.Err)
	}
	return fmt.Errorf("zmx daemon: %w", err)
}

// frame is one message: an 8-byte header, then the payload.
//
// **The header is 8 bytes in both protocols, laid out differently.** Before zmx 1.0 it is a packed
// struct of a u8 tag and a u32 length, which Zig sizes as its u40 backing integer - 8 bytes, the
// length at offset 1 and three zero bytes of padding. A 5-byte header shifts every byte after it:
// the first real daemon this ran against read a payload byte as tag 5, Kill, and shut itself down.
// From 1.0 it is an extern struct: tag, protocol version, two reserved bytes, the length at offset 4.
func frame(proto Protocol, tag byte, payload []byte) []byte {
	b := make([]byte, headerLen, headerLen+len(payload))
	b[0] = tag
	if proto == ProtocolV1 {
		b[1] = v1Version
		binary.LittleEndian.PutUint32(b[4:8], uint32(len(payload)))
	} else {
		binary.LittleEndian.PutUint32(b[1:5], uint32(len(payload)))
	}
	return append(b, payload...)
}

// payloadLen reads the length out of a header in the given protocol.
func payloadLen(proto Protocol, header []byte) uint32 {
	if proto == ProtocolV1 {
		return binary.LittleEndian.Uint32(header[4:8])
	}
	return binary.LittleEndian.Uint32(header[1:5])
}

// headerLen is @sizeOf(ipc.Header) in the daemon, in both protocols: see frame.
const headerLen = 8

// v1Version is ipc.PROTOCOL_VERSION in zmx 1.x.
const v1Version = 1

// sizeFrames is a size message. The old daemon is sent both encodings, 8-byte then 4-byte, as its
// own attach does, because it drops the length it does not expect; zmx 1.x takes only the 8-byte
// struct, so it is sent that alone.
func sizeFrames(proto Protocol, tag byte, s Size) []byte {
	p := make([]byte, 8)
	binary.LittleEndian.PutUint16(p[0:2], uint16(s.Rows))
	binary.LittleEndian.PutUint16(p[2:4], uint16(s.Cols))
	if proto == ProtocolV1 {
		return frame(proto, tag, p)
	}
	return append(frame(proto, tag, p), frame(proto, tag, p[:4])...)
}
