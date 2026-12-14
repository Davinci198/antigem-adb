package claude

// Subagents by session, with the Agent tool call each one belongs to: the API of the AntiGem VS Code extension
// (GET /api/claude/sessions/{id}/subagents and /subagents/{agent}/history?from=<byte>). The app lists subagents as
// their own chat rows instead (subagents.go, listSubagents); both read the same files:
//
//	~/.claude/projects/<project>/<sessionId>/subagents/agent-<agentId>.jsonl
//	~/.claude/projects/<project>/<sessionId>/subagents/agent-<agentId>.meta.json
//	  ({agentType, description, toolUseId, parentAgentId?, requestShape, finished?})

import (
	"bytes"
	"encoding/json"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"sync"
	"time"
)

var agentIDRe = regexp.MustCompile(`^[A-Za-z0-9_-]{1,64}$`)

// A subagent without `finished` whose transcript changed this recently may still be running (the CLI writes a line per
// model request; one whose process died never gets `finished`). The extension narrows it down further (its Agent
// card, task notifications, the chat's turn and process).
const subagentRunningWindow = 15 * time.Minute

// SubagentSummary is one subagent run of a session.
type SubagentSummary struct {
	AgentID       string `json:"agent_id"`
	AgentType     string `json:"agent_type"`
	Description   string `json:"description"`
	ToolUseID     string `json:"tool_use_id"`
	ParentAgentID string `json:"parent_agent_id,omitempty"`
	Background    bool   `json:"background"`
	Finished      bool   `json:"finished"`
	Running       bool   `json:"running"`
	CreatedAt     int64  `json:"created_at"`
	UpdatedAt     int64  `json:"updated_at"`
	SizeBytes     int64  `json:"size_bytes"`
	// Title is the name the user gave it (POST /sessions/agent-<id>/title), "" = none
	Title string `json:"title,omitempty"`
}

type cachedSubagentMeta struct {
	mod  time.Time
	meta subagentMeta
}

var (
	subagentMetaCacheMu sync.Mutex
	subagentMetaCache   = map[string]cachedSubagentMeta{}
)

// readSubagentMetaCached reads a .meta.json, cached by its modification time.
func readSubagentMetaCached(path string) (subagentMeta, bool) {
	fi, err := os.Stat(path)
	if err != nil {
		return subagentMeta{}, false
	}
	subagentMetaCacheMu.Lock()
	c, ok := subagentMetaCache[path]
	subagentMetaCacheMu.Unlock()
	if ok && c.mod.Equal(fi.ModTime()) {
		return c.meta, true
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return subagentMeta{}, false
	}
	var meta subagentMeta
	if json.Unmarshal(data, &meta) != nil {
		return subagentMeta{}, false
	}
	subagentMetaCacheMu.Lock()
	subagentMetaCache[path] = cachedSubagentMeta{mod: fi.ModTime(), meta: meta}
	subagentMetaCacheMu.Unlock()
	return meta, true
}

// subagentDirOf is <project>/<session id>/subagents for a transcript path.
func subagentDirOf(transcript string) string {
	return filepath.Join(strings.TrimSuffix(transcript, ".jsonl"), "subagents")
}

// subagentSummaries reads a session's subagents (oldest first). nil when there are none.
func subagentSummaries(transcript string) []SubagentSummary {
	dir := subagentDirOf(transcript)
	if _, err := os.Stat(dir); err != nil {
		return nil
	}
	files, _ := filepath.Glob(filepath.Join(dir, subagentPrefix+"*.jsonl"))
	var out []SubagentSummary
	now := time.Now()
	for _, f := range files {
		id := strings.TrimSuffix(strings.TrimPrefix(filepath.Base(f), subagentPrefix), ".jsonl")
		if !agentIDRe.MatchString(id) {
			continue
		}
		fi, err := os.Stat(f)
		if err != nil || fi.Size() == 0 {
			continue
		}
		s := SubagentSummary{AgentID: id, UpdatedAt: fi.ModTime().UnixMilli(), SizeBytes: fi.Size()}
		if meta, ok := readSubagentMetaCached(strings.TrimSuffix(f, ".jsonl") + ".meta.json"); ok {
			s.AgentType = meta.AgentType
			s.Description = meta.Description
			s.ToolUseID = meta.ToolUseID
			s.ParentAgentID = meta.ParentAgentID
			s.Background = meta.RequestShape == "background"
			s.Finished = meta.Finished != nil && *meta.Finished
		}
		s.Running = !s.Finished && now.Sub(fi.ModTime()) < subagentRunningWindow
		s.CreatedAt = firstTimestamp(f)
		if s.CreatedAt == 0 {
			s.CreatedAt = s.UpdatedAt
		}
		out = append(out, s)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].CreatedAt < out[j].CreatedAt })
	return out
}

var (
	createdCacheMu sync.Mutex
	createdCache   = map[string]int64{}
)

// firstTimestamp is the time of a transcript's first line (cached: it never changes).
func firstTimestamp(path string) int64 {
	createdCacheMu.Lock()
	t, ok := createdCache[path]
	createdCacheMu.Unlock()
	if ok {
		return t
	}
	f, err := os.Open(path)
	if err != nil {
		return 0
	}
	defer f.Close()
	head := make([]byte, 16<<10)
	n, _ := f.Read(head)
	forEachLine(head[:n], func(l transcriptLine) {
		if t == 0 && l.Timestamp != "" {
			if ts, err := time.Parse(time.RFC3339Nano, l.Timestamp); err == nil {
				t = ts.UnixMilli()
			}
		}
	})
	if t != 0 {
		createdCacheMu.Lock()
		createdCache[path] = t
		createdCacheMu.Unlock()
	}
	return t
}

// SessionWithSubagents is a chat as ListSessionsWithSubagents lists it.
type SessionWithSubagents struct {
	SessionSummary
	Subagents []SubagentSummary `json:"subagents,omitempty"`
}

// ListSessionsWithSubagents is ListSessions without the subagent rows, each chat carrying its subagent runs instead.
func (m *Manager) ListSessionsWithSubagents() []SessionWithSubagents {
	all := m.ListSessions()
	out := make([]SessionWithSubagents, 0, len(all))
	for _, s := range all {
		if s.Subagent {
			continue
		}
		out = append(out, SessionWithSubagents{SessionSummary: s, Subagents: m.Subagents(s.ID)})
	}
	return out
}

// Subagents lists a session's subagent runs.
func (m *Manager) Subagents(id string) []SubagentSummary {
	t := m.FindTranscript(id)
	if t == "" {
		return nil
	}
	out := subagentSummaries(t)
	if len(out) > 0 {
		titles := m.subagentTitles()
		for i := range out {
			out[i].Title = titles[subagentPrefix+out[i].AgentID]
		}
	}
	return out
}

// SubagentHistory returns a subagent's transcript entries (user / assistant / system) in file order, starting at
// byte offset from (0 = the whole transcript; a subagent's transcript only grows), and the offset to continue from
// (the end of the last complete line).
func (m *Manager) SubagentHistory(id, agentID string, from int64) ([]json.RawMessage, int64, error) {
	if !agentIDRe.MatchString(agentID) {
		return nil, 0, os.ErrNotExist
	}
	t := m.FindTranscript(id)
	if t == "" {
		return nil, 0, os.ErrNotExist
	}
	f, err := os.Open(filepath.Join(subagentDirOf(t), subagentPrefix+agentID+".jsonl"))
	if err != nil {
		return nil, 0, err
	}
	defer f.Close()
	fi, err := f.Stat()
	if err != nil {
		return nil, 0, err
	}
	if from < 0 || from > fi.Size() {
		from = 0
	}
	data := make([]byte, fi.Size()-from)
	n, _ := f.ReadAt(data, from)
	data = data[:n]
	// a line still being written is read next time
	end := bytes.LastIndexByte(data, '\n') + 1
	data = data[:end]
	out := []json.RawMessage{}
	for _, b := range bytes.Split(data, []byte{'\n'}) {
		if len(b) == 0 || b[0] != '{' {
			continue
		}
		var l transcriptLine
		if json.Unmarshal(b, &l) != nil || l.UUID == "" {
			continue
		}
		if l.Type == "user" || l.Type == "assistant" || l.Type == "system" {
			out = append(out, append(json.RawMessage{}, b...))
		}
	}
	return out, from + int64(end), nil
}

// Paged clients read a subagent in file order. The parent-chain filter for
// normal sessions would discard sidechain entries here.
func (m *Manager) subagentPage(id, agentID string, budget, before int64) (*historyPlan, error) {
	if !agentIDRe.MatchString(agentID) {
		return nil, os.ErrNotExist
	}
	parent := m.FindTranscript(id)
	if parent == "" {
		return nil, os.ErrNotExist
	}
	path := filepath.Join(subagentDirOf(parent), subagentPrefix+agentID+".jsonl")
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	plan := &historyPlan{path: path}
	err = scanLines(f, func(off int64, b []byte) {
		if before >= 0 && off >= before {
			return
		}
		var h historyHead
		if json.Unmarshal(b, &h) != nil || h.UUID == "" {
			return
		}
		switch h.Type {
		case "user":
			if !h.IsMeta && !bytes.Contains(b, []byte(`"tool_result"`)) {
				plan.prompts = append(plan.prompts, len(plan.lines))
			}
		case "assistant", "system":
		default:
			return
		}
		plan.lines = append(plan.lines, historySpan{off: off, n: int64(len(b))})
	})
	if err != nil {
		return nil, err
	}
	plan.tail(budget, before)
	return plan, nil
}
