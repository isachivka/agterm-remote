package zmxhold

import (
	"bytes"
	"context"
	"testing"
	"time"

	"github.com/isachivka/agterm-remote/bridge/internal/zmxhold/zmxholdtest"
)

// expectV1 checks one frame a zmx 1.x daemon read: its tag and its payload.
func expectV1(t *testing.T, got zmxholdtest.Frame, tag byte, payload []byte) {
	t.Helper()
	if got.Tag != tag || !bytes.Equal(got.Payload, payload) {
		t.Errorf("frame = tag %d % x, want tag %d % x", got.Tag, got.Payload, tag, payload)
	}
}

var size200x41 = []byte{200, 0, 41, 0, 0, 0, 0, 0}

// The regression: a zmx 1.x daemon throws away a hold framed the old way, so what the phone typed
// never reached the pty while the bridge reported it typed.
func TestAV1DaemonRejectsTheOldHeader(t *testing.T) {
	d := zmxholdtest.StartProto(t, 1)
	h, err := Open(context.Background(), d.Path, ProtocolLegacy, Size{Rows: tall, Cols: columns})
	if err == nil {
		_ = h.Type([]byte("cd pets\r"))
		defer h.Close()
	}
	deadline := time.Now().Add(2 * time.Second)
	for d.Rejected() == 0 && time.Now().Before(deadline) {
		time.Sleep(5 * time.Millisecond)
	}
	if d.Rejected() == 0 || len(d.Frames()) != 0 {
		t.Fatalf("rejected %d, frames %+v: the fake no longer models zmx 1.x", d.Rejected(), d.Frames())
	}
}

func TestAV1HoldIntroducesItselfClaimsAndTypes(t *testing.T) {
	d := zmxholdtest.StartProto(t, 1)
	h, err := Open(context.Background(), d.Path, ProtocolV1, Size{Rows: tall, Cols: columns})
	if err != nil {
		t.Fatal(err)
	}
	defer h.Close()
	if err := h.Type([]byte("cd pets\r")); err != nil {
		t.Fatal(err)
	}
	// zmx 1.x takes the 8-byte size only, so each size goes out once. "cd pets" claims by itself,
	// so no paste goes before it.
	got := d.AwaitFrames(t, 4)
	expectV1(t, got[0], tagInit, size200x41)
	expectV1(t, got[1], tagInput, []byte(ClaimInput))
	expectV1(t, got[2], tagResize, size200x41)
	expectV1(t, got[3], tagInput, []byte("cd pets\r"))
	if len(got) != 4 || d.Rejected() != 0 {
		t.Fatalf("frames %+v, rejected %d", got, d.Rejected())
	}
}

func TestAV1HoldAnswersTheSizeQuestionAndReleases(t *testing.T) {
	d := zmxholdtest.StartProto(t, 1)
	h, err := Open(context.Background(), d.Path, ProtocolV1, Size{Rows: tall, Cols: columns})
	if err != nil {
		t.Fatal(err)
	}
	d.AwaitFrames(t, 3)
	// The daemon sends some output, then asks; the reader must frame both in the 1.x layout.
	d.Send(t, 0, tagOutput, []byte("screen"))
	d.Send(t, 0, tagResize, nil)
	got := d.AwaitFrames(t, 4)
	expectV1(t, got[3], tagResize, size200x41)

	if err := h.Release(Size{Rows: 56, Cols: 164}); err != nil {
		t.Fatal(err)
	}
	got = d.AwaitFrames(t, 6)
	expectV1(t, got[4], tagResize, []byte{56, 0, 164, 0, 0, 0, 0, 0})
	expectV1(t, got[5], tagDetach, nil)
}

func TestRestoreOnAV1Daemon(t *testing.T) {
	d := zmxholdtest.StartProto(t, 1)
	if err := Restore(context.Background(), d.Path, ProtocolV1, Size{Rows: 56, Cols: 164}); err != nil {
		t.Fatal(err)
	}
	got := d.AwaitFrames(t, 2)
	expectV1(t, got[0], tagInit, []byte{56, 0, 164, 0, 0, 0, 0, 0})
	expectV1(t, got[1], tagDetach, nil)
	if d.Rejected() != 0 {
		t.Fatal("rejected")
	}
}

func TestV1HeaderBytes(t *testing.T) {
	got := frame(ProtocolV1, tagInput, []byte("ab"))
	want := []byte{0, 1, 0, 0, 2, 0, 0, 0, 'a', 'b'}
	if !bytes.Equal(got, want) {
		t.Fatalf("% x, want % x", got, want)
	}
}

// managed opens a managed hold against a daemon that answers with the given role.
func managed(t *testing.T, role byte) (*zmxholdtest.Daemon, *Hold, error) {
	t.Helper()
	d := zmxholdtest.StartProto(t, 1)
	go func() {
		for len(d.Frames()) < 2 {
			time.Sleep(time.Millisecond)
		}
		d.Send(t, 0, tagRole, []byte{1, 0, 0, 0, role, 0, 0, 0})
	}()
	ctx, cancel := context.WithTimeout(context.Background(), 500*time.Millisecond)
	defer cancel()
	h, err := OpenManaged(ctx, d.Path, Size{Rows: tall, Cols: columns})
	return d, h, err
}

func TestAManagedHoldIsLedByTheDaemonsWordAndTypesNothing(t *testing.T) {
	d, h, err := managed(t, 1)
	if err != nil {
		t.Fatal(err)
	}
	defer h.Close()
	got := d.AwaitFrames(t, 2)
	expectV1(t, got[0], tagManage, []byte{1})
	expectV1(t, got[1], tagInit, size200x41)
	if len(got) != 2 {
		t.Fatalf("frames %+v: a managed hold must put nothing on the pty", got)
	}
	select {
	case <-h.Lost():
		t.Fatal("lost while leading")
	default:
	}
	d.Send(t, 0, tagRole, []byte{2, 0, 0, 0, 2, 0, 0, 0})
	select {
	case <-h.Lost():
	case <-time.After(2 * time.Second):
		t.Fatal("the daemon said somebody else leads, and the hold did not")
	}
}

func TestAManagedHoldIsLostWithItsConnection(t *testing.T) {
	_, h, err := managed(t, 1)
	if err != nil {
		t.Fatal(err)
	}
	h.Close()
	select {
	case <-h.Lost():
	case <-time.After(2 * time.Second):
		t.Fatal("the connection is gone and the hold still claims to lead")
	}
}

func TestAManagedHoldThatWasNotGivenTheLeadIsAnError(t *testing.T) {
	if _, h, err := managed(t, 2); err == nil {
		h.Close()
		t.Fatal("a follower was reported as leading")
	}
}

func TestDetectReadsTheFormatFromTheDaemonItself(t *testing.T) {
	for _, want := range []Protocol{ProtocolLegacy, ProtocolV1} {
		d := zmxholdtest.StartProto(t, byte(want))
		got, err := Detect(context.Background(), d.Path)
		if err != nil || got != want {
			t.Errorf("Detect = %v, %v; want %v", got, err, want)
		}
		if frames := d.Frames(); len(frames) != 0 {
			t.Errorf("the probe sent more than its question: %+v", frames)
		}
	}
}
