package pages

import (
	"errors"
	"net"
	"sync"
	"time"
)

const (
	// outboxBytes is what may wait for a slow phone, per view.
	outboxBytes = 16 << 20
	// roomWait is how long a reader of agterm may stand still for room. agterm gives a peer that does
	// not read five seconds and then drops the page's channel; the second drop ends an HTML page as
	// dismissed. Giving up first returns it to the Mac instead.
	roomWait = 3 * time.Second
)

var errSlow = errors.New("the phone is not keeping up")

// outbox stands between agterm and the phone, so that a mobile connection that stalls for a moment
// does not stop anybody reading agterm.
type outbox struct {
	mu     sync.Mutex
	lines  [][]byte
	size   int
	closed bool
	// wake and room each hold one token: something to write, something was written.
	wake, room chan struct{}
}

func newOutbox() *outbox {
	return &outbox{wake: make(chan struct{}, 1), room: make(chan struct{}, 1)}
}

func signal(c chan struct{}) {
	select {
	case c <- struct{}{}:
	default:
	}
}

// put queues a line, waiting for room for a while.
func (o *outbox) put(line []byte) error {
	limit := time.NewTimer(roomWait)
	defer limit.Stop()
	for {
		o.mu.Lock()
		if o.closed {
			o.mu.Unlock()
			// The next one waiting must hear it too.
			signal(o.room)
			return net.ErrClosed
		}
		if o.size == 0 || o.size+len(line) <= outboxBytes {
			o.lines = append(o.lines, line)
			o.size += len(line)
			more := o.size < outboxBytes
			o.mu.Unlock()
			signal(o.wake)
			if more {
				signal(o.room)
			}
			return nil
		}
		o.mu.Unlock()
		select {
		case <-o.room:
		case <-limit.C:
			return errSlow
		}
	}
}

// take returns the next line, or false once the box is closed and empty. ready runs before the line is
// written unless the box is closing, when the deadline finish set is the one that holds.
func (o *outbox) take(ready func()) ([]byte, bool) {
	for {
		o.mu.Lock()
		if len(o.lines) > 0 {
			line := o.lines[0]
			o.lines[0] = nil
			o.lines = o.lines[1:]
			o.size -= len(line)
			if !o.closed {
				ready()
			}
			o.mu.Unlock()
			signal(o.room)
			return line, true
		}
		closed := o.closed
		o.mu.Unlock()
		if closed {
			return nil, false
		}
		<-o.wake
	}
}

// finish queues the last line there will be and closes the box. What is already queued still goes,
// under the deadline that last sets.
func (o *outbox) finish(line []byte, last func()) {
	o.mu.Lock()
	if !o.closed {
		o.lines = append(o.lines, line)
		o.closed = true
	}
	last()
	o.mu.Unlock()
	signal(o.wake)
	signal(o.room)
}

// abandon closes the box and drops what is in it.
func (o *outbox) abandon() {
	o.mu.Lock()
	o.closed, o.lines, o.size = true, nil, 0
	o.mu.Unlock()
	signal(o.room)
}
