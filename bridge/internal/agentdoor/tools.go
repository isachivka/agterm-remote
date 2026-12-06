package agentdoor

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"time"

	"github.com/isachivka/agterm-remote/bridge/internal/agentkey"
	"github.com/isachivka/agterm-remote/bridge/internal/agterm"
	"github.com/isachivka/agterm-remote/bridge/internal/api"
	"github.com/isachivka/agterm-remote/bridge/internal/keys"
)

var errNoSuchTool = errors.New("no such tool")

const (
	defaultScreenLines = 120
	// blankRunKeep is how many consecutive blank rows read_screen keeps. A Claude Code pane is mostly
	// air between its transcript and its composer (measured on 2026-12-06: 30 rows read back as 25
	// blank ones and the composer), and an agent paying per token should get the text.
	blankRunKeep = 1
	// typePause separates two writes to one pty, so a key after a paste is read as a key rather than
	// as the tail of the paste - the same reason the phone's path splits them.
	typePause = 300 * time.Millisecond
)

type tool struct {
	Name        string         `json:"name"`
	Description string         `json:"description"`
	InputSchema map[string]any `json:"inputSchema"`
}

func obj(props map[string]any, required ...string) map[string]any {
	s := map[string]any{"type": "object", "properties": props, "additionalProperties": false}
	if len(required) > 0 {
		s["required"] = required
	}
	return s
}

func str(desc string) map[string]any { return map[string]any{"type": "string", "description": desc} }

func toolList() []tool {
	sessionID := str("Session id (a UUID from list_sessions, start_agent or create_session).")
	return []tool{
		{
			Name: "list_sessions",
			Description: "List the agterm sessions you can see: id, name, workspace, cwd, the foreground " +
				"program, agent status (active, blocked = waiting for input, completed, idle) and whether you created it.",
			InputSchema: obj(map[string]any{}),
		},
		{
			Name: "start_agent",
			Description: "Open a new session in a directory, start the owner's coding agent there and paste the " +
				"prompt into it, then submit. Returns the session id. Poll read_screen / list_sessions to follow it.",
			InputSchema: obj(map[string]any{
				"prompt": str("The task for the agent. Up to 4 KB; line breaks allowed."),
				"cwd":    str("Absolute directory to work in. Defaults to the allowed root."),
				"name":   str("Optional sidebar label for the session."),
			}, "prompt"),
		},
		{
			Name:        "create_session",
			Description: "Open a new plain shell session in a directory. Returns the session id.",
			InputSchema: obj(map[string]any{
				"cwd":  str("Absolute directory. Defaults to the allowed root."),
				"name": str("Optional sidebar label for the session."),
			}),
		},
		{
			Name: "send_text",
			Description: "Type into a session: text (pasted if it has line breaks), then optionally a named key, " +
				"then optionally Enter. Keys: " + strings.Join(keys.Names(), ", ") + ".",
			InputSchema: obj(map[string]any{
				"session_id": sessionID,
				"text":       str("Text to type. No control characters."),
				"key":        str("A named key to press after the text."),
				"submit":     map[string]any{"type": "boolean", "description": "Press Enter at the end."},
			}, "session_id"),
		},
		{
			Name:        "read_screen",
			Description: "Read the last lines of a session's screen and scrollback as plain text; runs of blank rows are collapsed.",
			InputSchema: obj(map[string]any{
				"session_id": sessionID,
				"lines": map[string]any{"type": "integer", "minimum": api.MinLines, "maximum": api.MaxLines,
					"description": fmt.Sprintf("How many lines, default %d.", defaultScreenLines)},
			}, "session_id"),
		},
		{
			Name:        "close_session",
			Description: "Close a session you created. Whatever runs in it is ended.",
			InputSchema: obj(map[string]any{"session_id": sessionID}, "session_id"),
		},
	}
}

func textResult(text string) map[string]any {
	return map[string]any{"content": []map[string]any{{"type": "text", "text": text}}}
}

func toolError(msg string) map[string]any {
	r := textResult(msg)
	r["isError"] = true
	return r
}

func jsonResult(v any) (map[string]any, error) {
	raw, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		return nil, err
	}
	r := textResult(string(raw))
	r["structuredContent"] = v
	return r, nil
}

// call runs one tool and logs it: key, tool, argument summary, outcome.
func (d *Door) call(ctx context.Context, key agentkey.Key, name string, raw json.RawMessage) (map[string]any, error) {
	if len(raw) == 0 || string(raw) == "null" {
		raw = json.RawMessage("{}")
	}
	var (
		result  map[string]any
		summary string
		err     error
	)
	switch name {
	case "list_sessions":
		result, err = d.listSessions(ctx, key)
	case "start_agent":
		var a struct{ Prompt, Cwd, Name string }
		if err = strictDecode(raw, &a); err == nil {
			summary = fmt.Sprintf("cwd=%q prompt=%dB", a.Cwd, len(a.Prompt))
			result, summary, err = d.startAgent(ctx, key, a.Prompt, a.Cwd, a.Name, summary)
		}
	case "create_session":
		var a struct{ Cwd, Name string }
		if err = strictDecode(raw, &a); err == nil {
			summary = fmt.Sprintf("cwd=%q", a.Cwd)
			result, summary, err = d.createSession(ctx, key, a.Cwd, a.Name, summary)
		}
	case "send_text":
		var a struct {
			SessionID string `json:"session_id"`
			Text      string `json:"text"`
			Key       string `json:"key"`
			Submit    bool   `json:"submit"`
		}
		if err = strictDecode(raw, &a); err == nil {
			summary = fmt.Sprintf("session=%s text=%dB key=%q submit=%t", a.SessionID, len(a.Text), a.Key, a.Submit)
			result, err = d.sendText(ctx, key, canonical(a.SessionID), a.Text, a.Key, a.Submit)
		}
	case "read_screen":
		var a struct {
			SessionID string `json:"session_id"`
			Lines     int    `json:"lines"`
		}
		if err = strictDecode(raw, &a); err == nil {
			summary = fmt.Sprintf("session=%s lines=%d", a.SessionID, a.Lines)
			result, err = d.readScreen(ctx, key, canonical(a.SessionID), a.Lines)
		}
	case "close_session":
		var a struct {
			SessionID string `json:"session_id"`
		}
		if err = strictDecode(raw, &a); err == nil {
			summary = fmt.Sprintf("session=%s", a.SessionID)
			result, err = d.closeSession(ctx, key, canonical(a.SessionID))
		}
	default:
		d.logf("agent door: key=%s tool=%q -> no such tool", key.Name, name)
		return nil, fmt.Errorf("%w %q", errNoSuchTool, name)
	}
	outcome := "ok"
	if err != nil {
		outcome = "refused: " + err.Error()
	}
	d.logf("agent door: key=%s tool=%s %s -> %s", key.Name, name, summary, outcome)
	return result, err
}

func strictDecode(raw json.RawMessage, into any) error {
	dec := json.NewDecoder(strings.NewReader(string(raw)))
	dec.DisallowUnknownFields()
	if err := dec.Decode(into); err != nil {
		return fmt.Errorf("arguments: %v", err)
	}
	return nil
}

// canonical upper-cases an id: agterm hands them out upper-case, and the ownership registry keys on
// the id as agterm gave it.
func canonical(id string) string { return strings.ToUpper(strings.TrimSpace(id)) }

var uuidShape = regexp.MustCompile(`^[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}$`)

// ListedSession is one row of list_sessions.
type ListedSession struct {
	ID         string   `json:"id"`
	Name       string   `json:"name"`
	Title      string   `json:"title,omitempty"`
	Workspace  string   `json:"workspace"`
	Cwd        string   `json:"cwd,omitempty"`
	Foreground []string `json:"foreground,omitempty"`
	Status     string   `json:"status"`
	Mine       bool     `json:"mine"`
}

func (d *Door) listSessions(ctx context.Context, key agentkey.Key) (map[string]any, error) {
	tree, err := d.terminal.Tree(ctx)
	if err != nil {
		return nil, fmt.Errorf("agterm: %v", err)
	}
	live := map[string]bool{}
	out := []ListedSession{}
	for _, ws := range tree.Workspaces {
		for _, s := range ws.Sessions {
			live[s.ID] = true
		}
	}
	d.owned.prune(live)
	for _, ws := range tree.Workspaces {
		for _, s := range ws.Sessions {
			mine := d.owned.owner(s.ID) == key.Name
			if !mine && key.Scope != agentkey.ScopeAll {
				continue
			}
			status := s.Status
			if status == "" {
				status = "idle"
			}
			out = append(out, ListedSession{
				ID: s.ID, Name: s.Name, Title: s.Title, Workspace: ws.Name, Cwd: s.Cwd,
				Foreground: s.Foreground, Status: status, Mine: mine,
			})
		}
	}
	return jsonResult(map[string]any{"sessions": out})
}

// resolveCwd confines a requested directory to the key's root, after resolving symlinks on both.
func resolveCwd(key agentkey.Key, requested string) (string, error) {
	root, err := filepath.EvalSymlinks(key.CwdRoot)
	if err != nil {
		return "", fmt.Errorf("the allowed root is not available: %v", err)
	}
	if requested == "" {
		return root, nil
	}
	if !filepath.IsAbs(requested) {
		return "", errors.New("cwd must be an absolute path")
	}
	// Confined twice: lexically BEFORE the file system is touched with anything the caller sent, and
	// again after symlinks are resolved, so a link inside the root cannot lead out of it.
	cleaned := filepath.Clean(requested)
	if !within(root, cleaned) && !within(filepath.Clean(key.CwdRoot), cleaned) {
		return "", fmt.Errorf("cwd must be inside %s", root)
	}
	resolved, err := filepath.EvalSymlinks(cleaned)
	if err != nil {
		return "", errors.New("cwd does not exist")
	}
	// Inline rather than through within(), so the guards sit where a static analyser can see them.
	// A resolved path has no `..` element; one that still contains `..` is refused outright.
	if strings.Contains(resolved, "..") {
		return "", errors.New("cwd must not contain ..")
	}
	if resolved != root && !strings.HasPrefix(resolved, strings.TrimSuffix(root, string(filepath.Separator))+string(filepath.Separator)) {
		return "", fmt.Errorf("cwd must be inside %s", root)
	}
	info, err := os.Stat(resolved)
	if err != nil || !info.IsDir() {
		return "", errors.New("cwd is not a directory")
	}
	return resolved, nil
}

// within reports whether path is root or below it. Both must be clean and absolute.
func within(root, path string) bool {
	if path == root {
		return true
	}
	return strings.HasPrefix(path, strings.TrimSuffix(root, string(filepath.Separator))+string(filepath.Separator))
}

func label(name string) (string, error) {
	if name == "" {
		return "", nil
	}
	return keys.Label(name)
}

func (d *Door) create(ctx context.Context, key agentkey.Key, cwd, name, command string) (string, string, error) {
	dir, err := resolveCwd(key, cwd)
	if err != nil {
		return "", "", err
	}
	lbl, err := label(name)
	if err != nil {
		return "", "", err
	}
	workspace, err := keys.Label(key.Workspace)
	if err != nil {
		return "", "", fmt.Errorf("the key's workspace name: %v", err)
	}
	id, err := d.terminal.NewAgentSession(ctx, agterm.AgentSession{
		Cwd: dir, Command: command, Name: lbl, Workspace: workspace,
	})
	if err != nil {
		return "", "", fmt.Errorf("agterm: %v", err)
	}
	if err := d.owned.add(id, key.Name, d.now()); err != nil {
		// The session exists and nothing records it as this key's: say so rather than leave an
		// own-scoped key unable to reach what it just made without knowing why.
		return id, dir, fmt.Errorf("session %s was created but could not be recorded as yours: %v", id, err)
	}
	return id, dir, nil
}

func (d *Door) createSession(ctx context.Context, key agentkey.Key, cwd, name, summary string) (map[string]any, string, error) {
	id, dir, err := d.create(ctx, key, cwd, name, "")
	if err != nil {
		return nil, summary, err
	}
	summary = fmt.Sprintf("cwd=%q session=%s", dir, id)
	r, err := jsonResult(map[string]any{"session_id": id, "cwd": dir})
	return r, summary, err
}

// agentLaunch is the command sent to agterm for the owner's agent command: a login shell, so the
// owner's PATH applies whichever session mode agterm is in. The owner's string is single-quoted; the
// key file refuses a single quote in it (see agentkey), so no escaping is needed and none is done.
func agentLaunch(command string) (string, error) {
	if strings.ContainsAny(command, "'\x00\n\r") {
		return "", errors.New("the key's agent command contains a quote or a line break; reissue the key")
	}
	return "/bin/zsh -lc '" + command + "'", nil
}

// agentBinary is the program start_agent waits to see in the foreground.
func agentBinary(command string) string {
	fields := strings.Fields(command)
	if len(fields) == 0 {
		return ""
	}
	return filepath.Base(fields[0])
}

func (d *Door) startAgent(ctx context.Context, key agentkey.Key, prompt, cwd, name, summary string) (map[string]any, string, error) {
	// The prompt is checked BEFORE anything is created, so a prompt that cannot be pasted does not
	// leave an agent session behind waiting for nothing.
	if _, err := keys.Paste(prompt); err != nil {
		return nil, summary, fmt.Errorf("prompt: %v", err)
	}
	launch, err := agentLaunch(key.AgentCommand)
	if err != nil {
		return nil, summary, err
	}
	id, dir, err := d.create(ctx, key, cwd, name, launch)
	if err != nil {
		return nil, summary, err
	}
	summary = fmt.Sprintf("cwd=%q prompt=%dB session=%s", dir, len(prompt), id)

	if err := d.awaitAgent(ctx, id, agentBinary(key.AgentCommand)); err != nil {
		return nil, summary, fmt.Errorf("session %s was opened but the agent is not ready (%v); the prompt was NOT sent - read_screen it, then send_text or close_session", id, err)
	}
	if d.asksForTrust(ctx, id) {
		return nil, summary, fmt.Errorf("session %s: the agent is asking whether to trust this folder; the prompt was NOT sent - read_screen it, answer with send_text, then send the prompt", id)
	}
	if resp := d.bridge.Handle(ctx, api.Request{Verb: api.VerbType, Session: id, Paste: prompt}); !resp.OK {
		return nil, summary, fmt.Errorf("session %s: the prompt could not be typed: %s", id, refusal(resp))
	}
	if err := d.sleep(ctx, typePause); err != nil {
		return nil, summary, err
	}
	if resp := d.bridge.Handle(ctx, api.Request{Verb: api.VerbType, Session: id, Key: "enter"}); !resp.OK {
		return nil, summary, fmt.Errorf("session %s: the prompt was pasted but not submitted: %s", id, refusal(resp))
	}
	r, err := jsonResult(map[string]any{"session_id": id, "cwd": dir, "agent": agentBinary(key.AgentCommand), "prompt_sent": true})
	return r, summary, err
}

// awaitAgent waits until the agent is the session's foreground program and its screen has drawn and
// settled - two consecutive reads, identical and not blank. Typing before that would land in the
// login shell, where a prompt is a command line.
func (d *Door) awaitAgent(ctx context.Context, id, binary string) error {
	deadline := d.now().Add(d.readyTimeout)
	previous := ""
	for {
		if !d.now().Before(deadline) {
			return errors.New("timed out waiting for it to start")
		}
		tree, err := d.terminal.Tree(ctx)
		if err != nil {
			return fmt.Errorf("agterm: %v", err)
		}
		s, ok := findSession(tree, id)
		if !ok {
			return errors.New("the session closed")
		}
		if foregroundIs(s.Foreground, binary) {
			resp := d.bridge.Handle(ctx, api.Request{Verb: api.VerbScreen, Session: id, Lines: 40})
			if resp.OK && resp.Text != nil {
				screen := *resp.Text
				if strings.TrimSpace(screen) != "" && screen == previous {
					return nil
				}
				previous = screen
			}
		}
		if err := d.sleep(ctx, d.readyPoll); err != nil {
			return err
		}
	}
}

// asksForTrust reports whether the agent opened on a folder-trust question. Claude Code asks it in a
// directory it has not seen, and a prompt pasted into that dialog is lost while the Enter after it
// answers the question - so the door stops and says so instead of deciding for the owner.
func (d *Door) asksForTrust(ctx context.Context, id string) bool {
	resp := d.bridge.Handle(ctx, api.Request{Verb: api.VerbScreen, Session: id, Lines: 40})
	if !resp.OK || resp.Text == nil {
		return false
	}
	screen := strings.ToLower(*resp.Text)
	return strings.Contains(screen, "trust") && strings.Contains(screen, "folder")
}

func foregroundIs(argv []string, binary string) bool {
	if binary == "" || len(argv) == 0 {
		return false
	}
	return filepath.Base(argv[0]) == binary
}

func findSession(tree *agterm.Tree, id string) (agterm.Session, bool) {
	for _, ws := range tree.Workspaces {
		for _, s := range ws.Sessions {
			if strings.EqualFold(s.ID, id) {
				return s, true
			}
		}
	}
	return agterm.Session{}, false
}

// reach decides whether a key may read or type into a session.
func (d *Door) reach(ctx context.Context, key agentkey.Key, id string) error {
	if !uuidShape.MatchString(id) {
		return errors.New("session_id must be a full session UUID")
	}
	if d.owned.owner(id) == key.Name {
		return nil
	}
	if key.Scope != agentkey.ScopeAll {
		return errors.New("no session by that id that you created")
	}
	tree, err := d.terminal.Tree(ctx)
	if err != nil {
		return fmt.Errorf("agterm: %v", err)
	}
	if _, ok := findSession(tree, id); !ok {
		return errors.New("no session by that id")
	}
	return nil
}

func refusal(resp api.Response) string {
	if resp.Error != "" {
		return resp.Error
	}
	return "the bridge refused"
}

func (d *Door) sendText(ctx context.Context, key agentkey.Key, id, text, named string, submit bool) (map[string]any, error) {
	if text == "" && named == "" && !submit {
		return nil, errors.New("give text, key or submit")
	}
	if err := d.reach(ctx, key, id); err != nil {
		return nil, err
	}
	if named != "" {
		if _, err := keys.Key(named); err != nil {
			return nil, err
		}
	}
	steps := []api.Request{}
	if text != "" {
		req := api.Request{Verb: api.VerbType, Session: id, Text: text}
		if strings.ContainsAny(text, "\n") {
			req = api.Request{Verb: api.VerbType, Session: id, Paste: text}
		}
		steps = append(steps, req)
	}
	if named != "" {
		steps = append(steps, api.Request{Verb: api.VerbType, Session: id, Key: named})
	}
	if submit {
		steps = append(steps, api.Request{Verb: api.VerbType, Session: id, Key: "enter"})
	}
	for i, req := range steps {
		if i > 0 {
			if err := d.sleep(ctx, typePause); err != nil {
				return nil, err
			}
		}
		if resp := d.bridge.Handle(ctx, req); !resp.OK {
			return nil, fmt.Errorf("typing: %s", refusal(resp))
		}
	}
	return textResult("sent"), nil
}

func (d *Door) readScreen(ctx context.Context, key agentkey.Key, id string, lines int) (map[string]any, error) {
	if err := d.reach(ctx, key, id); err != nil {
		return nil, err
	}
	if lines == 0 {
		lines = defaultScreenLines
	}
	resp := d.bridge.Handle(ctx, api.Request{Verb: api.VerbScreen, Session: id, Lines: lines})
	if !resp.OK || resp.Text == nil {
		return nil, fmt.Errorf("reading: %s", refusal(resp))
	}
	return textResult(squeezeBlank(*resp.Text, blankRunKeep)), nil
}

// squeezeBlank keeps at most keep consecutive blank rows. Plain text only: styled.Squeeze re-emits
// SGR state after a gap, which is right for the phone's coloured reads and is noise here.
func squeezeBlank(text string, keep int) string {
	lines := strings.Split(text, "\n")
	out := make([]string, 0, len(lines))
	run := 0
	for _, line := range lines {
		if strings.TrimSpace(line) == "" {
			run++
			if run > keep {
				continue
			}
		} else {
			run = 0
		}
		out = append(out, line)
	}
	return strings.Join(out, "\n")
}

func (d *Door) closeSession(ctx context.Context, key agentkey.Key, id string) (map[string]any, error) {
	if !uuidShape.MatchString(id) {
		return nil, errors.New("session_id must be a full session UUID")
	}
	// Whatever the scope: a key closes only what it created.
	if d.owned.owner(id) != key.Name {
		return nil, errors.New("you can close only sessions you created")
	}
	if resp := d.bridge.Handle(ctx, api.Request{Verb: api.VerbSessionClose, Session: id}); !resp.OK {
		return nil, fmt.Errorf("closing: %s", refusal(resp))
	}
	_ = d.owned.remove(id)
	return textResult("closed"), nil
}
