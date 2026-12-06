package agterm_test

import (
	"context"
	"encoding/json"
	"testing"

	"github.com/isachivka/agterm-remote/bridge/internal/agterm"
	"github.com/isachivka/agterm-remote/bridge/internal/agterm/agtermtest"
)

// The agent door's create, on the wire: the fields agtermctl itself sends for
// `session new --cwd --command --name --workspace-name --create-workspace --no-select`, and
// noSelect ALWAYS, so an agent never moves the owner's selection.
func TestAnAgentSessionIsCreatedInTheBackgroundWithItsCwdAndCommand(t *testing.T) {
	fake := agtermtest.Start(t, func(agtermtest.Request) any {
		return agtermtest.OK(map[string]any{"id": "AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEEE"})
	})
	c := agterm.New(fake.Path)
	id, err := c.NewAgentSession(context.Background(), agterm.AgentSession{
		Cwd: "/tmp/project", Command: "/bin/zsh -lc 'claude'", Name: "task", Workspace: "agents",
	})
	if err != nil || id != "AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEEE" {
		t.Fatalf("id %q err %v", id, err)
	}
	got := fake.Requests()
	if len(got) != 1 || got[0].Cmd != "session.new" || got[0].Target != "" {
		t.Fatalf("requests %+v", got)
	}
	var args map[string]any
	if err := json.Unmarshal(got[0].Args, &args); err != nil {
		t.Fatal(err)
	}
	want := map[string]any{
		"cwd": "/tmp/project", "command": "/bin/zsh -lc 'claude'", "name": "task",
		"workspaceName": "agents", "createWorkspace": true, "noSelect": true,
	}
	if len(args) != len(want) {
		t.Errorf("args %v, want exactly %v", args, want)
	}
	for k, v := range want {
		if args[k] != v {
			t.Errorf("args[%s] = %v, want %v", k, args[k], v)
		}
	}
}

// A plain shell for the agent door: no command key at all, rather than an empty one agterm might
// read as "run nothing".
func TestAnAgentShellSessionCarriesNoCommand(t *testing.T) {
	fake := agtermtest.Start(t, func(agtermtest.Request) any {
		return agtermtest.OK(map[string]any{"id": "AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEEE"})
	})
	if _, err := agterm.New(fake.Path).NewAgentSession(context.Background(), agterm.AgentSession{Cwd: "/tmp"}); err != nil {
		t.Fatal(err)
	}
	var args map[string]any
	_ = json.Unmarshal(fake.Requests()[0].Args, &args)
	if _, ok := args["command"]; ok {
		t.Errorf("a shell session carried a command: %v", args)
	}
	if _, ok := args["createWorkspace"]; ok {
		t.Errorf("no workspace was named, yet one would be created: %v", args)
	}
}
