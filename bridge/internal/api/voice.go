package api

import (
	"bufio"
	"context"
	"encoding/json"
	"io"
	"os/exec"
	"sync"
	"time"

	"github.com/isachivka/agterm-remote/bridge/internal/speech"
)

type phoneKey struct{}

// WithPhone scopes queued audio to the authenticated client across reconnects.
func WithPhone(ctx context.Context, certificate []byte) context.Context {
	return context.WithValue(ctx, phoneKey{}, string(certificate))
}

type VoiceTarget struct {
	ID    string `json:"id"`
	Peer  string `json:"peer"`
	Group string `json:"group"`
	Title string `json:"title"`
}

// One paired phone, one mailbox return address, independent of the local microphone.
type voiceWorker struct {
	mu    sync.Mutex
	owner string
	cmd   *exec.Cmd
	input io.WriteCloser
	lines *bufio.Scanner
}

func (w *voiceWorker) start() error {
	cmd, err := speech.Command("-m", "voice.phone")
	if err != nil {
		return err
	}
	in, err := cmd.StdinPipe()
	if err != nil {
		return err
	}
	out, err := cmd.StdoutPipe()
	if err != nil {
		in.Close()
		return err
	}
	if err := cmd.Start(); err != nil {
		in.Close()
		out.Close()
		return err
	}
	w.cmd, w.input, w.lines = cmd, in, bufio.NewScanner(out)
	w.lines.Buffer(nil, 18<<20)
	return nil
}

func (w *voiceWorker) call(ctx context.Context, r Request) Response {
	if r.Verb == "voice-send" {
		if validateSessionID(r.Session) != nil || len(r.Peer) < 1 || len(r.Peer) > 128 || len(r.Content) > 5120000 || len(r.Content) < 10668 {
			return Response{Error: "Invalid voice request"}
		}
	} else if r.Content != "" || len(r.Clip) > 64 || (r.Verb != "voice-poll" && r.Verb != "voice-list") {
		return Response{Error: "Invalid voice request"}
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	if ctx.Err() != nil {
		return Response{Error: "Voice cancelled"}
	}
	owner, _ := ctx.Value(phoneKey{}).(string)
	if owner == "" {
		return Response{Error: "Voice requires a paired phone"}
	}
	if w.cmd != nil && w.owner != owner {
		w.input.Close()
		go w.cmd.Wait()
		w.cmd = nil
	}
	w.owner = owner
	if w.cmd == nil && w.start() != nil {
		return Response{Error: "Voice is not configured on the Mac"}
	}
	cmd := w.cmd
	deadline := time.AfterFunc(60*time.Second, func() { _ = cmd.Process.Kill() })
	defer deadline.Stop()
	req := Request{Verb: r.Verb, Session: r.Session, Peer: r.Peer, Clip: r.Clip, Content: r.Content}
	var reply Response
	if json.NewEncoder(w.input).Encode(req) == nil && w.lines.Scan() && json.Unmarshal(w.lines.Bytes(), &reply) == nil {
		return reply
	}
	w.input.Close()
	_ = cmd.Process.Kill()
	_ = cmd.Wait()
	w.cmd = nil
	return Response{Error: "Voice worker stopped. Check the Mac setup"}
}
