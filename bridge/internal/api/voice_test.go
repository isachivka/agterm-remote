package api

import (
	"context"
	"strings"
	"testing"
)

func TestVoiceRequiresPairedDeviceAndExactTarget(t *testing.T) {
	h := New(nil, "")
	ctx := context.Background()
	if got := h.Handle(ctx, Request{Verb: "voice-list"}); got.OK || got.Error != "Voice requires a paired phone" {
		t.Fatal("unpaired access to speech")
	}
	ctx = WithPhone(ctx, []byte("test"))
	for _, r := range []Request{
		{Verb: "voice-send", Session: "active", Peer: "a", Content: strings.Repeat("A", 11000)},
		{Verb: "voice-send", Session: "aaaaaaaa-bbbb-cccc-dddd-000000000000", Content: strings.Repeat("A", 11000)},
		{Verb: "voice-send", Session: "aaaaaaaa-bbbb-cccc-dddd-000000000000", Peer: "a", Content: "too short"},
		{Verb: "voice-poll", Clip: strings.Repeat("x", 65)},
	} {
		if got := h.Handle(ctx, r); got.OK || got.Error != "Invalid voice request" {
			t.Fatalf("unexpected reply: %+v", got)
		}
	}
	if h.speech.cmd != nil {
		t.Fatal("invalid input started worker")
	}
}
