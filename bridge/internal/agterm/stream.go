package agterm

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"sync"
	"time"
)

// maxFrameBytes caps one line of a stream in either direction. agterm's own cap on a presentation
// frame is 256 KiB and a page's files travel in 64 KiB pieces, so this is room and not a target.
const maxFrameBytes = 1 << 20

// streamWriteTimeout is agterm's own patience with a peer that does not read, mirrored.
const streamWriteTimeout = 5 * time.Second

// Stream is one of the two connections agterm keeps open after its one reply. Everything else on
// that socket is one request and one answer - see the package comment.
//
// The mutex that serialises requests is held for the opening round trip only. agterm hands an adopted
// connection to threads of its own, so an open stream takes nothing from its accept loop.
type Stream struct {
	conn net.Conn
	r    *bufio.Reader
	wmu  sync.Mutex
}

// Present opens the presentation stream of one session: what agterm would show of it to a viewer
// elsewhere, and the way that viewer answers. The caller must send its hello at once.
func (c *Client) Present(ctx context.Context, session string) (*Stream, error) {
	return c.open(ctx, request{Cmd: "zmx.present", Target: session})
}

// ServePage claims a page agterm offered on a presentation stream. The token is agterm's, good for
// one claim and for thirty seconds, and **it must never come from the phone**: see internal/pages.
func (c *Client) ServePage(ctx context.Context, token string) (*Stream, error) {
	return c.open(ctx, request{Cmd: "session.overlay.page.serve", Target: token})
}

func (c *Client) open(ctx context.Context, req request) (*Stream, error) {
	c.mu.Lock()
	defer c.mu.Unlock()

	ctx, cancel := context.WithTimeout(ctx, deadline)
	defer cancel()
	var d net.Dialer
	conn, err := d.DialContext(ctx, "unix", c.path)
	if err != nil {
		return nil, fmt.Errorf("%w: %v", ErrUnavailable, err)
	}
	if dl, ok := ctx.Deadline(); ok {
		_ = conn.SetDeadline(dl)
	}
	s := &Stream{conn: conn, r: bufio.NewReader(conn)}
	line, err := json.Marshal(req)
	if err == nil {
		_, err = conn.Write(append(line, '\n'))
	}
	if err != nil {
		conn.Close()
		return nil, fmt.Errorf("%w: %v", ErrUnavailable, err)
	}
	raw, err := s.ReadLine()
	if err != nil {
		conn.Close()
		return nil, fmt.Errorf("%w: %v", ErrUnavailable, err)
	}
	var resp response
	if err := json.Unmarshal(raw, &resp); err != nil {
		conn.Close()
		return nil, fmt.Errorf("%w: malformed response", ErrUnavailable)
	}
	if !resp.OK {
		conn.Close()
		return nil, errors.New(resp.Error)
	}
	_ = conn.SetDeadline(time.Time{})
	return s, nil
}

// ReadLine blocks for the next frame, without its newline. It ends when either side closes.
func (s *Stream) ReadLine() ([]byte, error) { return ReadFrame(s.r) }

// WriteLine sends one frame. Safe for concurrent use.
func (s *Stream) WriteLine(line []byte) error {
	s.wmu.Lock()
	defer s.wmu.Unlock()
	_ = s.conn.SetWriteDeadline(time.Now().Add(streamWriteTimeout))
	_, err := s.conn.Write(append(line[:len(line):len(line)], '\n'))
	return err
}

func (s *Stream) Close() error { return s.conn.Close() }

// ReadFrame reads to the next newline, refusing to grow past the frame cap.
func ReadFrame(r *bufio.Reader) ([]byte, error) {
	var line []byte
	for {
		part, err := r.ReadSlice('\n')
		line = append(line, part...)
		if len(line) > maxFrameBytes {
			return nil, errors.New("frame too large")
		}
		if err == nil {
			return line[:len(line)-1], nil
		}
		if !errors.Is(err, bufio.ErrBufferFull) {
			return nil, err
		}
	}
}
