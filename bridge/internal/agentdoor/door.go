// Package agentdoor is the bridge's second door: an MCP server, over streamable HTTP, for programs
// the owner has issued an API key to - a home assistant that wants to start an agent on this Mac,
// hand it a task, read what it did and answer its questions.
//
// # What this is, said plainly
//
// **Remote code execution on the owner's Mac, as the owner, from another machine.** A key holder can
// open a shell session and type into it. Nothing below pretends otherwise; what it does is keep the
// blast radius small and every use on the record:
//
//   - **Off unless asked for.** No --agent-listen, no listener. No key in the key file, no caller.
//   - **Its own listener, never the phone's port.** The phone's door is pinned mutual TLS inside a
//     WebSocket, refuses everything else with one identical wall, and has nothing a password could
//     open. A key-authenticated HTTP API on that same port would make the public port only as strong
//     as the weaker of the two, and would give unauthenticated callers distinct answers to tell the
//     paths apart. So this is a separate port the owner binds - to the LAN, typically - and publishes
//     or not on its own. An ALPN on the phone's port was rejected for the same reason and one more:
//     an MCP client cannot speak TLS inside a WebSocket.
//   - **A key per client** (internal/agentkey): hashed at rest, compared in constant time, revocable
//     by name with immediate effect, and named on every log line.
//   - **A closed set of tools**, each built from verbs this bridge already has. No tool takes a
//     command: start_agent runs the command the OWNER put in the key file, and the caller supplies
//     only a directory (confined to the key's root) and a prompt (pasted into the agent as text).
//   - **Own-scoped by default.** A key sees and drives only the sessions it created. A key the owner
//     issues with scope `all` may also read and type into the owner's other sessions; no key may
//     close a session it did not create.
//   - **Every call logged**: key, tool, and a summary of the arguments - ids, directories, sizes.
//     Never the text typed, the prompt, or the screen, by the same rule as the phone's path.
//   - **Unauthenticated callers cost nothing that accumulates**: a 401 with no body, counted and
//     reported once a minute rather than logged per request, behind a concurrency bound.
//
// # The protocol, as much of it as is spoken
//
// MCP streamable HTTP, stateless: POST /mcp carries one JSON-RPC message and gets one JSON reply.
// No SSE stream (GET answers 405, which the transport defines as "this server offers none"), no
// session id, no batches. Methods: initialize, ping, tools/list, tools/call; notifications are
// accepted with 202.
package agentdoor

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/netip"
	"strings"
	"sync"
	"time"

	"github.com/isachivka/agterm-remote/bridge/internal/agentkey"
	"github.com/isachivka/agterm-remote/bridge/internal/agterm"
	"github.com/isachivka/agterm-remote/bridge/internal/api"
)

// Path is where the MCP endpoint lives.
const Path = "/mcp"

const (
	// maxBody bounds one request. A prompt is at most 4 KB of keys.Paste; the rest is envelope.
	maxBody = 64 << 10
	// maxInFlight bounds concurrent requests of any kind, authenticated or not. Excess callers get a
	// 503 at once rather than a queue.
	maxInFlight = 8
	// callTimeout bounds one tool call. start_agent waits for the agent to come up inside it.
	callTimeout = 90 * time.Second
	// refusalWindow is how often refused requests are reported, as a count.
	refusalWindow = time.Minute
)

// Keys authenticates a presented key. *agentkey.Store satisfies it.
type Keys interface {
	Authenticate(presented string) (agentkey.Key, bool)
}

// Terminal is the part of agterm the door talks to directly: the tree, for listing and readiness, and
// the one creator made for it. *agterm.Client satisfies it.
type Terminal interface {
	Tree(ctx context.Context) (*agterm.Tree, error)
	NewAgentSession(ctx context.Context, s agterm.AgentSession) (string, error)
}

// Bridge is the phone's verb handler, reused for reading, typing and closing so the door inherits
// every rule those verbs already enforce (control-character refusal, pane resolution, held panes).
// *api.Handler satisfies it.
type Bridge interface {
	Handle(ctx context.Context, req api.Request) api.Response
}

// Door is the MCP endpoint. It is an http.Handler.
type Door struct {
	keys     Keys
	terminal Terminal
	bridge   Bridge
	owned    *owned
	version  string

	slots chan struct{}
	allow []netip.Prefix

	// Seams for tests.
	now          func() time.Time
	sleep        func(ctx context.Context, d time.Duration) error
	logf         func(format string, args ...any)
	readyTimeout time.Duration
	readyPoll    time.Duration

	refusedMu  sync.Mutex
	refused    int
	refusedEnd time.Time
}

// New builds the door. stateDir holds the session ownership registry.
func New(keys Keys, terminal Terminal, bridge Bridge, stateDir, version string) *Door {
	return &Door{
		keys: keys, terminal: terminal, bridge: bridge, owned: newOwned(stateDir), version: version,
		slots:        make(chan struct{}, maxInFlight),
		allow:        DefaultAllow,
		now:          time.Now,
		sleep:        sleepCtx,
		logf:         log.Printf,
		readyTimeout: 45 * time.Second,
		readyPoll:    700 * time.Millisecond,
	}
}

func sleepCtx(ctx context.Context, d time.Duration) error {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-t.C:
		return nil
	}
}

// SetAllow narrows the source filter. See ParseAllow.
func (d *Door) SetAllow(allow []netip.Prefix) { d.allow = allow }

// ServeHTTP authenticates first and does nothing else for a caller who fails: no routing, no body
// read, no distinct answer per path.
func (d *Door) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	select {
	case d.slots <- struct{}{}:
		defer func() { <-d.slots }()
	default:
		w.WriteHeader(http.StatusServiceUnavailable)
		return
	}

	// A peer outside the allowed ranges is dropped: no status line, nothing to fingerprint, counted
	// with the unauthenticated ones.
	if !Allowed(d.allow, r.RemoteAddr) {
		d.countRefusal()
		if hj, ok := w.(http.Hijacker); ok {
			if conn, _, err := hj.Hijack(); err == nil {
				_ = conn.Close()
				return
			}
		}
		w.WriteHeader(http.StatusForbidden)
		return
	}

	key, ok := d.authenticate(r)
	if !ok {
		d.countRefusal()
		w.Header().Set("WWW-Authenticate", `Bearer realm="agterm-remote"`)
		w.WriteHeader(http.StatusUnauthorized)
		return
	}
	// A browser sends Origin; an agent does not. Refusing it closes DNS-rebinding and cross-site
	// paths outright, which the MCP transport asks servers to do.
	if r.Header.Get("Origin") != "" {
		w.WriteHeader(http.StatusForbidden)
		return
	}
	if r.URL.Path != Path {
		w.WriteHeader(http.StatusNotFound)
		return
	}
	if r.Method != http.MethodPost {
		w.Header().Set("Allow", http.MethodPost)
		w.WriteHeader(http.StatusMethodNotAllowed)
		return
	}

	body, err := io.ReadAll(io.LimitReader(r.Body, maxBody+1))
	if err != nil {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	if len(body) > maxBody {
		w.WriteHeader(http.StatusRequestEntityTooLarge)
		return
	}

	reply, status := d.rpc(r.Context(), key, body)
	if reply == nil {
		w.WriteHeader(status)
		return
	}
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(reply)
}

func (d *Door) authenticate(r *http.Request) (agentkey.Key, bool) {
	h := r.Header.Get("Authorization")
	const bearer = "Bearer "
	if len(h) <= len(bearer) || !strings.EqualFold(h[:len(bearer)], bearer) {
		return agentkey.Key{}, false
	}
	return d.keys.Authenticate(strings.TrimSpace(h[len(bearer):]))
}

// countRefusal records a refused request and reports the count at most once a window.
func (d *Door) countRefusal() {
	d.refusedMu.Lock()
	defer d.refusedMu.Unlock()
	now := d.now()
	if d.refusedEnd.IsZero() {
		d.refusedEnd = now.Add(refusalWindow)
	}
	d.refused++
	if !now.Before(d.refusedEnd) {
		d.logf("agent door: refused %d request(s) (no valid key, or not from an allowed address) in the last window", d.refused)
		d.refused = 0
		d.refusedEnd = now.Add(refusalWindow)
	}
}

// Flush reports a pending refusal count. Called when the door stops.
func (d *Door) Flush() {
	d.refusedMu.Lock()
	defer d.refusedMu.Unlock()
	if d.refused > 0 {
		d.logf("agent door: refused %d request(s) (no valid key, or not from an allowed address) in the last window", d.refused)
		d.refused = 0
	}
}

// JSON-RPC.

type rpcRequest struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id,omitempty"`
	Method  string          `json:"method"`
	Params  json.RawMessage `json:"params,omitempty"`
}

type rpcError struct {
	Code    int    `json:"code"`
	Message string `json:"message"`
}

type rpcResponse struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id"`
	Result  any             `json:"result,omitempty"`
	Error   *rpcError       `json:"error,omitempty"`
}

const (
	codeParse          = -32700
	codeInvalidRequest = -32600
	codeMethodNotFound = -32601
	codeInvalidParams  = -32602
)

// Protocol versions this server answers to, newest first.
var protocolVersions = []string{"2025-06-18", "2025-03-26", "2024-11-05"}

func (d *Door) rpc(ctx context.Context, key agentkey.Key, body []byte) (any, int) {
	trimmed := strings.TrimSpace(string(body))
	if strings.HasPrefix(trimmed, "[") {
		return errorReply(json.RawMessage("null"), codeInvalidRequest, "batches are not supported"), http.StatusOK
	}
	var req rpcRequest
	if err := json.Unmarshal(body, &req); err != nil {
		return errorReply(json.RawMessage("null"), codeParse, "not a JSON-RPC message"), http.StatusOK
	}
	if req.JSONRPC != "2.0" || req.Method == "" {
		// A response or something else that is not a request: the transport says 202 for responses.
		if req.Method == "" && len(req.ID) > 0 {
			return nil, http.StatusAccepted
		}
		return errorReply(idOrNull(req.ID), codeInvalidRequest, "not a JSON-RPC 2.0 request"), http.StatusOK
	}
	if len(req.ID) == 0 || string(req.ID) == "null" {
		// A notification. Nothing to answer.
		return nil, http.StatusAccepted
	}

	switch req.Method {
	case "initialize":
		var p struct {
			ProtocolVersion string `json:"protocolVersion"`
		}
		_ = json.Unmarshal(req.Params, &p)
		version := protocolVersions[0]
		for _, v := range protocolVersions {
			if v == p.ProtocolVersion {
				version = v
			}
		}
		d.logf("agent door: key=%s initialize", key.Name)
		return okReply(req.ID, map[string]any{
			"protocolVersion": version,
			"capabilities":    map[string]any{"tools": map[string]any{"listChanged": false}},
			"serverInfo":      map[string]any{"name": "agterm-remote", "version": d.version},
			"instructions":    instructions(key),
		}), http.StatusOK
	case "ping":
		return okReply(req.ID, map[string]any{}), http.StatusOK
	case "tools/list":
		return okReply(req.ID, map[string]any{"tools": toolList()}), http.StatusOK
	case "tools/call":
		var p struct {
			Name      string          `json:"name"`
			Arguments json.RawMessage `json:"arguments"`
		}
		if err := json.Unmarshal(req.Params, &p); err != nil || p.Name == "" {
			return errorReply(req.ID, codeInvalidParams, "tools/call needs a name"), http.StatusOK
		}
		ctx, cancel := context.WithTimeout(ctx, callTimeout)
		defer cancel()
		result, err := d.call(ctx, key, p.Name, p.Arguments)
		if errors.Is(err, errNoSuchTool) {
			return errorReply(req.ID, codeInvalidParams, err.Error()), http.StatusOK
		}
		if err != nil {
			return okReply(req.ID, toolError(err.Error())), http.StatusOK
		}
		return okReply(req.ID, result), http.StatusOK
	default:
		return errorReply(req.ID, codeMethodNotFound, fmt.Sprintf("method %q is not offered", req.Method)), http.StatusOK
	}
}

func idOrNull(id json.RawMessage) json.RawMessage {
	if len(id) == 0 {
		return json.RawMessage("null")
	}
	return id
}

func okReply(id json.RawMessage, result any) rpcResponse {
	return rpcResponse{JSONRPC: "2.0", ID: id, Result: result}
}

func errorReply(id json.RawMessage, code int, msg string) rpcResponse {
	return rpcResponse{JSONRPC: "2.0", ID: id, Error: &rpcError{Code: code, Message: msg}}
}

func instructions(key agentkey.Key) string {
	scope := "You can see and drive only the sessions you created."
	if key.Scope == agentkey.ScopeAll {
		scope = "You can also list, read and type into the owner's other sessions, but close only your own."
	}
	return "agterm-remote: terminal sessions on the owner's Mac. start_agent opens a session in a " +
		"directory, starts the owner's coding agent there and pastes your prompt into it; poll " +
		"read_screen and list_sessions (status: active = working, blocked = waiting for an answer, " +
		"completed = done) and answer with send_text. " + scope +
		" Directories must be inside " + key.CwdRoot + "."
}
