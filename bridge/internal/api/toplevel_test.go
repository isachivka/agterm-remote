package api

import (
	"context"
	"encoding/json"
	"strings"
	"testing"

	"github.com/isachivka/agterm-remote/bridge/internal/agterm"
	"github.com/isachivka/agterm-remote/bridge/internal/agterm/agtermtest"
)

// listingOf answers `sessions` for a tree with these workspaces.
func listingOf(t *testing.T, workspaces string) Response {
	t.Helper()
	fake := agtermtest.Start(t, func(agtermtest.Request) any {
		return agtermtest.OK(map[string]any{"tree": json.RawMessage(`{"workspaces":[` + workspaces + `]}`)})
	})
	got := New(agterm.New(fake.Path), "").Handle(context.Background(), Request{Verb: VerbSessions})
	if !got.OK {
		t.Fatalf("refused: %s", got.Error)
	}
	return got
}

// agterm keeps its top-level sessions in a nameless workspace it lists LAST and draws FIRST.
func TestTopLevelSessionsComeFirstAsOnTheMac(t *testing.T) {
	got := listingOf(t, `
		{"id":"W1","name":"one","sessions":[{"id":"s1"}]},
		{"id":"W2","name":"two","sessions":[{"id":"s2"}]},
		{"id":"ROOT","name":"","root":true,"sessions":[{"id":"t1"},{"id":"t2"}]}`)
	var spaces, sessions []string
	for _, w := range got.Workspaces {
		spaces = append(spaces, w.ID)
		if w.Root != (w.ID == "ROOT") {
			t.Errorf("workspace %s: root = %t", w.ID, w.Root)
		}
		if w.Root && w.Name != "" {
			t.Errorf("the top level was given the name %q, and the Mac shows none", w.Name)
		}
	}
	for _, s := range got.Sessions {
		sessions = append(sessions, s.ID)
	}
	if s := strings.Join(spaces, " "); s != "ROOT W1 W2" {
		t.Errorf("workspaces = %s", s)
	}
	if s := strings.Join(sessions, " "); s != "t1 t2 s1 s2" {
		t.Errorf("sessions = %s", s)
	}
}

// An empty workspace is shown so that it can be used. An empty top level is nothing on the Mac either.
func TestAnEmptyTopLevelIsLeftOut(t *testing.T) {
	got := listingOf(t, `{"id":"W1","name":"one","sessions":[]},{"id":"ROOT","name":"","root":true,"sessions":[]}`)
	if len(got.Workspaces) != 1 || got.Workspaces[0].ID != "W1" {
		t.Errorf("workspaces = %+v, want W1 alone", got.Workspaces)
	}
}
