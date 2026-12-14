package memory

import (
	"bytes"
	"crypto/sha256"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"time"
)

const (
	maxCodeLines   = 15 // longer code blocks become "[kotlin code, 42 lines]" in history (the code itself is in git)
	maxSearchChats = 20
)

// Turn is one message of a chat as the app sends it: the user's text or the assistant's visible reply (no thinking,
// no tool calls).
type Turn struct {
	spool  *turnSpool
	offset int64
	length int
	ID     string `json:"id,omitempty"` // stable prompt id, distinguishes repeated identical exchanges
	Role   string `json:"role"`         // user | assistant | summary (a compacted chat's summary)
	Text   string `json:"text"`
	At     int64  `json:"at"` // unix ms, 0 when unknown
}

// SyncRequest is a chat after one of its turns finished (or when it was opened).
type SyncRequest struct {
	Guarded  bool   `json:"guarded,omitempty"`
	Revision string `json:"revision,omitempty"`
	Rewind   bool   `json:"rewind,omitempty"`
	tail     bool   // only set by the sync-tail route
	Project  string `json:"project"`
	Agent    string `json:"agent"`
	ChatID   string `json:"chat_id"`
	Title    string `json:"title"`
	History  bool   `json:"history"` // keep the chat's history file
	Turns    []Turn `json:"turns"`
}

type SyncResult struct {
	Revision    string        `json:"revision,omitempty"`
	Replace     bool          `json:"replace,omitempty"`
	AnchorID    string        `json:"anchor_id,omitempty"`
	NeedFull    bool          `json:"need_full"`
	Applied     []AppliedInfo `json:"applied"`      // memory blocks applied now (not the ones applied before)
	HistoryFile string        `json:"history_file"` // under the memory folder, "" when history is off
}

// A chained digest lets a complete snapshot verify its prefix without storing the chat
// in state.json. Timestamps can differ between a live message and a reload.
func digestTurns(seed string, turns []Turn) string {
	h := sha256.New()
	for _, t := range turns {
		h.Reset()
		fmt.Fprintf(h, "%s%d:%s%d:%s", seed, len(t.ID), t.ID, len(t.Role), t.Role)
		io.WriteString(h, t.content())
		seed = fmt.Sprintf("%x", h.Sum(nil))
	}
	return seed
}

func lastExchange(turns []Turn) string {
	for i := len(turns) - 1; i >= 0; i-- {
		if turns[i].Role == "user" {
			if turns[i].ID == "" {
				return ""
			}
			return digestTurns("", turns[i:])
		}
	}
	return ""
}

// Find the last saved exchange in a window, including the entire reply. Never
// accept a suffix on text alone, or when the same anchor occurs more than once.
func afterAnchor(turns []Turn, anchor string) int {
	if anchor == "" {
		return -1
	}
	match, end := -1, len(turns)
	for i := len(turns) - 1; i >= 0; i-- {
		if turns[i].Role != "user" {
			continue
		}
		if lastExchange(turns[i:end]) == anchor {
			if match >= 0 {
				return -1
			}
			match = end
		}
		end = i
	}
	return match
}

// Sync accepts a complete snapshot or a verified overlap from a recent page.
// An unverified page never changes the file or applies blocks.
func (m *Manager) Sync(req SyncRequest) (SyncResult, error) {
	res := SyncResult{Applied: []AppliedInfo{}}
	chatID := strings.TrimSpace(req.ChatID)
	if chatID == "" {
		return res, errors.New("no chat id")
	}
	project := normPath(req.Project)
	dir := projectDir(project)
	agent := strings.ToLower(strings.TrimSpace(req.Agent))

	m.mu.Lock()
	defer m.mu.Unlock()
	st := m.stateLocked()
	if e := st.Chats[chatID]; e != nil && m.shared[e.File] {
		return res, errors.New("cannot separate shared history files")
	}
	if m.dirty {
		if err := m.saveStateLocked(); err != nil {
			return res, err
		}
	}
	changed := false
	_, removed := st.Excluded[chatID]
	saveHistory := req.History && len(req.Turns) > 0 && !removed
	entry := st.Chats[chatID]
	existed := entry != nil
	previousFile := ""
	if existed {
		previousFile = entry.File
	}
	appendOnly := false
	var replace *boundary
	rename := false
	if saveHistory {
		res.Revision = revision(entry)
		if req.Revision != "" && req.Revision != res.Revision {
			return res, errors.New("history changed during sync")
		}
		same := entry != nil && entry.Agent == agent && entry.Project == project
		if same {
			fi, err := os.Stat(m.abs(entry.File))
			same = err == nil && fi.Size() == entry.Bytes
		}
		start := -1
		if same {
			rename = !entry.Edited && oneLine(req.Title) != "" && entry.Title != oneLine(req.Title)
			if req.tail {
				start = afterAnchor(req.Turns, entry.Anchor)
				// Replacing a reply requires a matching prompt, the stored
				// byte boundary and a second request confirming the revision.
				if start < 0 && entry.Anchor != "" && entry.Prompt != "" && len(entry.Recent) > 0 {
					at := -1
					for i, t := range req.Turns {
						if t.Role == "user" && t.ID == entry.AnchorID {
							if at >= 0 {
								at = -1
								break
							}
							at = i
						}
					}
					if at >= 0 && digestTurns("", req.Turns[at:at+1]) == entry.Prompt {
						if req.Revision == "" {
							res.NeedFull, res.Replace = true, true
							return res, nil
						}
						last := entry.Recent[len(entry.Recent)-1]
						replace = &last
						start = at
					}
				}
			} else if entry.Turns <= len(req.Turns) && entry.Digest != "" && digestTurns("", req.Turns[:entry.Turns]) == entry.Digest {
				start = entry.Turns
			}
		}
		if start >= 0 {
			req.Turns = req.Turns[start:]
			appendOnly = true
		} else if req.tail {
			res.NeedFull = true
			if same && entry.Anchor != "" {
				res.AnchorID = entry.AnchorID
				for _, t := range req.Turns {
					if t.ID == entry.AnchorID {
						res.AnchorID = ""
						break
					}
				}
			}
			return res, nil
		} else {
			// A complete, non-appending screen can arrive without a tail
			// probe. Require new clients to confirm its revision as well.
			if entry != nil && req.Guarded && req.Revision == "" {
				res.NeedFull, res.Replace = true, true
				return res, nil
			}
			if entry != nil && len(req.Turns) < entry.Turns && entry.stalePrefix(req.Turns) {
				if req.Rewind && req.Revision == "" {
					res.NeedFull, res.Replace = true, true
					return res, nil
				}
				if !req.Rewind {
					return res, errors.New("stale history prefix")
				}
			}
			var err error
			entry, err = m.historyEntryLocked(chatID, dir, req.Title, req.Turns)
			if err != nil {
				return res, err
			}
		}
	}
	if entry != nil {
		res.HistoryFile = entry.File
	}
	// the blocks first: the history file then notes what became of each one
	for _, t := range req.Turns {
		if t.Role != "assistant" {
			continue
		}
		for _, body := range FindBlocks(t.content()) {
			key := BlockKey(body)
			if _, done := st.Applied[key]; done {
				continue
			}
			rec := m.applyBlockLocked(key, body, project, dir, agent, chatID, res.HistoryFile)
			res.Applied = append(res.Applied, info(key, rec))
			changed = true
		}
	}
	if saveHistory && (len(req.Turns) > 0 || rename) {
		if err := m.writeHistoryLocked(entry, chatID, project, agent, req.Title, req.Turns, appendOnly, replace, rename); err != nil {
			if !existed {
				delete(st.Chats, chatID)
			} else if previousFile != entry.File {
				_ = os.Remove(m.abs(entry.File))
				entry.File = previousFile
			}
			if changed {
				m.dirty = true
			}
			return res, err
		}
		if existed && previousFile != entry.File {
			m.movedFrom = append(m.movedFrom, m.abs(previousFile))
			m.writeHistoryIndexLocked(historyDirOf(previousFile))
		}
		res.Revision = revision(entry)
		if appendOnly && !changed {
			return res, m.saveChatLocked(chatID)
		}
		changed = true
	}
	if changed {
		if err := m.saveStateLocked(); err != nil {
			return res, err
		}
	}
	return res, nil
}

// DeleteHistory removes a chat's history file (the user removed it, or the chat was deleted); the chat is not
// saved again.
func (m *Manager) DeleteHistory(chatID string) error {
	if chatID == "" {
		return errors.New("no chat id")
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	st := m.stateLocked()
	if e := st.Chats[chatID]; e != nil && m.shared[e.File] {
		return errors.New("cannot separate shared history files")
	}
	st.Excluded[chatID] = time.Now().UnixMilli()
	if e := st.Chats[chatID]; e != nil {
		if err := os.Remove(m.abs(e.File)); err != nil && !errors.Is(err, os.ErrNotExist) {
			return err
		}
		delete(st.Chats, chatID)
		m.writeHistoryIndexLocked(historyDirOf(e.File))
	}
	return m.saveStateLocked()
}

// ClearHistory removes every saved chat (those chats are not saved again; new ones are). Returns how many.
func (m *Manager) ClearHistory() (int, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	st := m.stateLocked()
	if len(m.shared) > 0 {
		return 0, errors.New("cannot separate shared history files")
	}
	now := time.Now().UnixMilli()
	dirs := map[string]bool{}
	n := 0
	for id, e := range st.Chats {
		if err := os.Remove(m.abs(e.File)); err != nil && !errors.Is(err, os.ErrNotExist) {
			return n, err
		}
		st.Excluded[id] = now
		delete(st.Chats, id)
		dirs[historyDirOf(e.File)] = true
		n++
	}
	for d := range dirs {
		m.writeHistoryIndexLocked(d)
	}
	return n, m.saveStateLocked()
}

// HistoryChat is one saved chat, for the app's history page.
type HistoryChat struct {
	ChatID  string `json:"chat_id"`
	Title   string `json:"title"`
	Agent   string `json:"agent"`
	Project string `json:"project"`
	File    string `json:"file"`
	Path    string `json:"path"`
	Started int64  `json:"started"`
	Updated int64  `json:"updated"`
	Edited  bool   `json:"edited"`
	Size    int64  `json:"size"`
}

func (m *Manager) historyChatLocked(id string, e *chatEntry) HistoryChat {
	h := HistoryChat{ChatID: id, Title: e.Title, Agent: e.Agent, Project: e.Project, File: e.File, Path: m.abs(e.File),
		Started: e.Started, Updated: e.Updated, Edited: e.Edited}
	if fi, err := os.Stat(h.Path); err == nil {
		h.Size = fi.Size()
	}
	return h
}

// HistoryList lists every saved chat, newest first.
func (m *Manager) HistoryList() []HistoryChat {
	m.mu.Lock()
	defer m.mu.Unlock()
	out := []HistoryChat{}
	for id, e := range m.stateLocked().Chats {
		out = append(out, m.historyChatLocked(id, e))
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Updated > out[j].Updated })
	return out
}

// HistoryGet returns a saved chat and its file's text.
func (m *Manager) HistoryGet(chatID string) (HistoryChat, string, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	e := m.stateLocked().Chats[chatID]
	if e == nil {
		return HistoryChat{}, "", errors.New("this chat has no saved history")
	}
	b, err := os.ReadFile(m.abs(e.File))
	if err != nil {
		return HistoryChat{}, "", err
	}
	return m.historyChatLocked(chatID, e), string(b), nil
}

// HistorySave writes the user's edit of a saved chat: kept from now on (new turns of the chat go at the end).
func (m *Manager) HistorySave(chatID, text string) (HistoryChat, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	st := m.stateLocked()
	e := st.Chats[chatID]
	if e == nil {
		return HistoryChat{}, errors.New("this chat has no saved history")
	}
	if m.shared[e.File] {
		return HistoryChat{}, errors.New("cannot separate shared history files")
	}
	text = strings.ReplaceAll(text, "\r\n", "\n")
	if !strings.HasSuffix(text, "\n") {
		text += "\n"
	}
	if err := writeFileAtomic(m.abs(e.File), []byte(text)); err != nil {
		return HistoryChat{}, err
	}
	// a "# title" first line renames it in the list
	if first := strings.TrimSpace(strings.SplitN(text, "\n", 2)[0]); strings.HasPrefix(first, "# ") {
		if t := oneLine(strings.TrimPrefix(first, "# ")); t != "" {
			e.Title = t
		}
	}
	e.Edited, e.Updated = true, max(e.Updated+1, time.Now().UnixMilli())
	e.Bytes = int64(len(text))
	m.writeHistoryIndexLocked(historyDirOf(e.File))
	return m.historyChatLocked(chatID, e), m.saveStateLocked()
}

func historyDirOf(rel string) string {
	parts := strings.Split(rel, "/")
	if len(parts) >= 2 {
		return parts[1]
	}
	return noProjectDir
}

func historyTitle(title string, turns []Turn) string {
	if title = oneLine(title); title == "" && len(turns) > 0 {
		title = firstLine(turns[0].content(), 60)
	}
	return title
}

// historyEntryLocked returns the chat's history entry, made on its first save (moved when the chat's project changed).
func (m *Manager) historyEntryLocked(chatID, dir, title string, turns []Turn) (*chatEntry, error) {
	st := m.stateLocked()
	if dir == "" {
		dir = noProjectDir
	}
	e := st.Chats[chatID]
	if e != nil {
		// Move the file intact, including any notes the user added.
		if old := historyDirOf(e.File); old != dir {
			target := m.unusedPathLocked("history/"+dir+"/"+filepath.Base(e.File), chatID)
			if err := os.MkdirAll(filepath.Dir(m.abs(target)), 0700); err != nil {
				return nil, err
			}
			if err := copyHistory(m.abs(e.File), m.abs(target)); err != nil && (!errors.Is(err, os.ErrNotExist) || e.Edited) {
				return nil, err
			}
			e.File = target
		}
		return e, nil
	}
	started := time.Now().UnixMilli()
	for _, t := range turns {
		if t.At > 0 {
			started = t.At
			break
		}
	}
	name := time.UnixMilli(started).Format("2006-01-02") + "_" + shortID(chatID) + fmt.Sprintf("_%.16x", sha256.Sum256([]byte(chatID)))
	if s := slug(historyTitle(title, turns), 40); s != "" {
		name += "_" + s
	}
	e = &chatEntry{File: m.unusedPathLocked("history/"+dir+"/"+name+".md", chatID), Started: started}
	st.Chats[chatID] = e
	return e, nil
}

// appendHistory writes only the new section. Roll back a short write. If the
// process dies mid-append the size check above forces a snapshot on restart.
func appendHistory(path string, text io.Reader) error {
	f, err := os.OpenFile(path, os.O_WRONLY|os.O_APPEND, 0)
	if err != nil {
		return err
	}
	defer f.Close()
	fi, err := f.Stat()
	if err != nil {
		return err
	}
	if _, err = io.Copy(f, text); err == nil {
		err = f.Sync()
	}
	if err != nil {
		_ = f.Truncate(fi.Size())
	}
	return err
}

// commonPrefix returns only verified message boundaries. Edited Markdown
// can contain arbitrary notes, so a divergent branch is appended, never cut.
func (e *chatEntry) commonPrefix(turns []Turn) int {
	start, matched := 0, 0
	hash := ""
	for _, b := range e.Recent {
		if b.Turns > len(turns) {
			break
		}
		hash = digestTurns(hash, turns[start:b.Turns])
		if hash != b.Digest {
			break
		}
		matched, start = b.Turns, b.Turns
	}
	if e.Turns <= len(turns) && e.Digest != "" && digestTurns("", turns[:e.Turns]) == e.Digest {
		return e.Turns
	}
	return matched
}

func (e *chatEntry) stalePrefix(turns []Turn) bool {
	for _, b := range e.Recent {
		if b.Turns == len(turns) {
			return digestTurns("", turns) == b.Digest
		}
	}
	// Outside the saved suffix, only an explicit rewind may discard an
	// unverified prefix. A changed first exchange is a different branch.
	end := 1
	for end < len(turns) && turns[end].Role != "user" {
		end++
	}
	return e.First == "" || digestTurns("", turns[:end]) == e.First
}

// Rewrite a title or a changed final exchange without loading the earlier
// file. The original stays intact until the replacement has been written.
func rewriteSuffix(path, oldTitle, title string, end int64, text io.Reader) error {
	in, err := os.Open(path)
	if err != nil {
		return err
	}
	defer in.Close()
	f, err := os.CreateTemp(filepath.Dir(path), ".history-*")
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	defer f.Close()
	if title != oldTitle {
		header := "# " + oldTitle + "\n"
		buf := make([]byte, len(header))
		if _, err = io.ReadFull(in, buf); err != nil || string(buf) != header {
			return errors.New("history header changed")
		}
		end -= int64(len(header))
		if _, err = io.WriteString(f, "# "+title+"\n"); err != nil {
			return err
		}
	}
	if _, err = io.CopyN(f, in, end); err != nil {
		return err
	}
	if _, err = io.Copy(f, text); err != nil {
		return err
	}
	if err = f.Sync(); err != nil {
		return err
	}
	if err = f.Close(); err != nil {
		return err
	}
	return os.Rename(f.Name(), path)
}

func (m *Manager) writeHistoryLocked(e *chatEntry, chatID, project, agent, title string, turns []Turn, appendOnly bool, replace *boundary, rename bool) error {
	next := *e
	next.Recent = append([]boundary(nil), e.Recent...)
	path := m.abs(e.File)
	offset := e.Bytes
	var b strings.Builder
	var rendered *os.File
	var written int64
	if len(turns) > 0 && turns[0].spool != nil {
		if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
			return err
		}
		var err error
		rendered, err = os.CreateTemp(filepath.Dir(path), ".render-*")
		if err != nil {
			return err
		}
		defer os.Remove(rendered.Name())
		defer rendered.Close()
	}
	flush := func() error {
		n, err := io.WriteString(rendered, b.String())
		written += int64(n)
		b.Reset()
		return err
	}
	skip := 0
	if !appendOnly {
		next.Digest, next.Turns, next.First, next.Recent = "", 0, "", nil
		if e.Edited {
			skip = e.commonPrefix(turns)
		} else {
			offset = 0
			rename = false
			next.Title = historyTitle(title, turns)
			fmt.Fprintf(&b, "# %s\n\n", next.Title)
			where := project
			if where == "" {
				where = "no project folder"
			}
			fmt.Fprintf(&b, "%s · chat %s · %s · started %s\n", agentName(agent), chatID, where, clock(e.Started))
		}
	} else if replace != nil {
		next.Digest, next.Turns = replace.Digest, replace.Turns
		next.Recent = next.Recent[:len(next.Recent)-1]
		if !e.Edited {
			offset = replace.Bytes
		}
	}
	if rename {
		next.Title = oneLine(title)
		delta := int64(len(next.Title) - len(e.Title))
		for i := range next.Recent {
			next.Recent[i].Bytes += delta
		}
	}
	base := offset
	if rename {
		base += int64(len(next.Title) - len(e.Title))
	}
	for i := 0; i < len(turns); {
		end := i + 1
		for end < len(turns) && turns[end].Role != "user" {
			end++
		}
		exchange := turns[i:end]
		if turns[i].Role == "user" {
			if len(next.Recent) == 16 {
				next.Recent = next.Recent[1:]
			}
			next.Recent = append(next.Recent, boundary{next.Turns, base + written + int64(b.Len()), next.Digest})
		}
		if next.Turns == 0 {
			next.First = digestTurns("", exchange)
		}
		next.Digest = digestTurns(next.Digest, exchange)
		next.Turns += len(exchange)
		if end == len(turns) {
			next.Anchor = lastExchange(exchange)
			next.AnchorID, next.Prompt = "", ""
			if next.Anchor != "" {
				next.AnchorID = exchange[0].ID
				next.Prompt = digestTurns("", exchange[:1])
			}
		}
		if end > skip {
			for k := max(skip, i); k < end; k++ {
				m.renderTurnsLocked(&b, turns[k:k+1])
				if rendered != nil && b.Len() >= 128<<10 {
					if err := flush(); err != nil {
						return err
					}
				}
			}
		}
		i = end
	}
	var text io.ReadSeeker
	if rendered != nil {
		if err := turns[0].spool.err; err != nil {
			return err
		}
		if err := flush(); err != nil {
			return err
		}
		text = io.NewSectionReader(rendered, 0, written)
	} else {
		written = int64(b.Len())
		text = strings.NewReader(b.String())
	}
	next.Bytes = base + written
	switch {
	case !appendOnly && !e.Edited:
		if rendered != nil {
			if err := rendered.Sync(); err != nil {
				return err
			}
			if err := rendered.Close(); err != nil {
				return err
			}
			if err := os.Rename(rendered.Name(), path); err != nil {
				return err
			}
		} else if err := writeFileAtomic(path, []byte(b.String())); err != nil {
			return err
		}
	case rename || (replace != nil && !e.Edited):
		if err := rewriteSuffix(path, e.Title, next.Title, offset, text); err != nil {
			return err
		}
	default:
		if !appendOnly {
			// A crash between appending and persisting the cursor can
			// leave a partial or complete suffix on an edited file.
			fi, err := os.Stat(path)
			if err != nil {
				return err
			}
			offset = fi.Size()
			if extra := offset - e.Bytes; e.Bytes > 0 && extra > 0 && extra <= written {
				f, err := os.Open(path)
				if err != nil {
					return err
				}
				prev, upcoming := sha256.New(), sha256.New()
				_, err = io.CopyN(prev, io.NewSectionReader(f, e.Bytes, extra), extra)
				f.Close()
				if err != nil {
					return err
				}
				if _, err = io.CopyN(upcoming, text, extra); err != nil {
					return err
				}
				if bytes.Equal(prev.Sum(nil), upcoming.Sum(nil)) {
					written -= extra
				} else if _, err = text.Seek(0, io.SeekStart); err != nil {
					return err
				}
			}
			next.Bytes = offset + written
		}
		if written > 0 {
			if err := appendHistory(path, text); err != nil {
				return err
			}
		}
	}
	next.Agent, next.Project, next.Updated = agent, project, max(e.Updated+1, time.Now().UnixMilli())
	dir := historyDirOf(e.File)
	updateIndex := !appendOnly || rename || m.indexHead[dir] != chatID || day(e.Updated) != day(next.Updated)
	*e = next
	if updateIndex {
		m.writeHistoryIndexLocked(dir)
	}
	return nil
}

func (m *Manager) renderTurnsLocked(b *strings.Builder, turns []Turn) {
	applied := m.stateLocked().Applied
	status := func(body string) *appliedBlock { return applied[BlockKey(body)] }
	for _, t := range turns {
		text := strings.TrimSpace(cleanText(t.content(), status))
		if text == "" {
			continue
		}
		switch t.Role {
		case "user":
			b.WriteString("\n## User")
		case "summary":
			b.WriteString("\n## Summary of the earlier conversation (written when the chat was compacted)")
		default:
			b.WriteString("\n## Assistant")
		}
		if t.At > 0 {
			b.WriteString(" · " + clock(t.At))
		}
		b.WriteString("\n\n" + text + "\n")
	}
}

// writeHistoryIndexLocked rewrites history/<dir>/INDEX.md: the project's chats, newest first.
func (m *Manager) writeHistoryIndexLocked(dir string) {
	if m.indexHead == nil {
		m.indexHead = map[string]string{}
	}
	delete(m.indexHead, dir)
	head := ""
	var latest int64
	st := m.stateLocked()
	prefix := "history/" + dir + "/"
	var list []*chatEntry
	for id, e := range st.Chats {
		if strings.HasPrefix(e.File, prefix) {
			if e.Updated > latest {
				head, latest = id, e.Updated
			}
			list = append(list, e)
		}
	}
	path := filepath.Join(m.root, "history", dir, "INDEX.md")
	if len(list) == 0 {
		_ = os.Remove(path)
		return
	}
	sort.Slice(list, func(i, j int) bool { return list[i].Updated > list[j].Updated })
	var b strings.Builder
	if dir == noProjectDir {
		b.WriteString("# Past chats without a project folder\n\n")
	} else {
		fmt.Fprintf(&b, "# Past chats of %s\n\n", projectName(dir, list[0].Project))
		if list[0].Project != "" {
			fmt.Fprintf(&b, "Project: %s\n", list[0].Project)
		}
	}
	b.WriteString("Newest first: last saved · agent · file · title. Each file has the user's messages and the assistants' replies (no tool output).\n\n")
	for _, e := range list {
		fmt.Fprintf(&b, "- %s · %s · %s · %s\n", day(e.Updated), agentName(e.Agent), filepath.Base(e.File), e.Title)
	}
	if writeFileAtomic(path, []byte(b.String())) == nil {
		m.indexHead[dir] = head
	}
}

func shortID(id string) string {
	var b strings.Builder
	for _, r := range id {
		if (r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || (r >= '0' && r <= '9') {
			b.WriteRune(r)
		}
	}
	s := strings.ToLower(b.String())
	if len(s) > 8 {
		if strings.HasPrefix(strings.ToLower(id), "ses") || strings.Contains(id, "_") {
			return s[len(s)-8:] // "ses_…": the end differs between chats
		}
		return s[:8]
	}
	if s == "" {
		return "chat"
	}
	return s
}

func agentName(agent string) string {
	switch agent {
	case "claude":
		return "Claude Code"
	case "codex":
		return "Codex"
	case "opencode":
		return "OpenCode"
	case "agy":
		return "Antigravity"
	case "dsh":
		return "DeepSeek Harness"
	case "", "user":
		return "User"
	}
	return agent
}

func clock(ms int64) string { return time.UnixMilli(ms).Format("2006-01-02 15:04") }

// ---------------------------------------------------------------------------------------------- cleaning

// cleanText: memory blocks become a one-line note of what became of them ([status] looks a block up; nil: unknown),
// long code blocks a placeholder, secrets are hidden.
func cleanText(text string, status func(body string) *appliedBlock) string {
	lines := splitLines(text)
	fences := topFences(lines)
	if len(fences) > 0 {
		var out []string
		next := 0
		for _, f := range fences {
			out = append(out, lines[next:f.start]...)
			switch {
			case isMemoryFence(f):
				body := strings.Join(f.body, "\n")
				var rec *appliedBlock
				if status != nil {
					rec = status(body)
				}
				out = append(out, memoryNote(parseBlock(body), rec))
			case len(f.body) > maxCodeLines:
				lang := strings.Fields(f.info + " ")
				name := "code"
				if len(lang) > 0 {
					name = lang[0] + " code"
				}
				out = append(out, fmt.Sprintf("[%s, %d lines]", name, len(f.body)))
			default:
				out = append(out, lines[f.start:f.end+1]...)
			}
			next = f.end + 1
		}
		out = append(out, lines[next:]...)
		lines = out
	}
	return redact(strings.Join(lines, "\n"))
}

// memoryNote is what a history file shows for a memory block: what became of it, as of this save.
func memoryNote(pb parsedBlock, rec *appliedBlock) string {
	name := cleanFile(pb.File)
	if name == "" {
		name = "a memory"
	}
	switch {
	case rec == nil:
		return "[Memory block for " + name + ", not applied]"
	case rec.Undone:
		return "[Memory change undone by the user: " + name + ". Do not save it again unless the user asks]"
	case rec.Action == "error":
		return "[Memory not saved (" + rec.Error + "): " + name + "]"
	case rec.Action == "deleted":
		return "[Deleted from memory: " + name + "]"
	case rec.Action == "updated":
		return "[Updated in memory: " + name + "]"
	}
	return "[Saved to memory: " + name + "]"
}

var secretPatterns = []*regexp.Regexp{
	regexp.MustCompile(`-----BEGIN [A-Z ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z ]*PRIVATE KEY-----`),
	regexp.MustCompile(`\bsk-[A-Za-z0-9_\-]{20,}`),
	regexp.MustCompile(`\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{30,}`),
	regexp.MustCompile(`\bgithub_pat_[A-Za-z0-9_]{30,}`),
	regexp.MustCompile(`\bAKIA[0-9A-Z]{16}\b`),
	regexp.MustCompile(`\bAIza[0-9A-Za-z_\-]{35}\b`),
	regexp.MustCompile(`\bxox[abprs]-[A-Za-z0-9\-]{10,}`),
	regexp.MustCompile(`(?i)\bbearer\s+[A-Za-z0-9._\-]{20,}`),
}

// redact hides things that look like keys and tokens.
func redact(s string) string {
	for _, re := range secretPatterns {
		s = re.ReplaceAllString(s, "[secret hidden]")
	}
	return s
}

// ---------------------------------------------------------------------------------------------- search

// HistoryHit is a past chat matching a search.
type HistoryHit struct {
	ChatID  string `json:"chat_id"`
	Title   string `json:"title"`
	Agent   string `json:"agent"`
	Project string `json:"project"`
	File    string `json:"file"`
	Path    string `json:"path"`
	Updated int64  `json:"updated"`
	Snippet string `json:"snippet"`
	Score   int    `json:"score"`
}

type SearchResult struct {
	Memories []*Memory    `json:"memories"`
	History  []HistoryHit `json:"history"`
}

// Search finds memories and past chats with the query's words ([project] limits the chats to one project).
func (m *Manager) Search(query, project string) SearchResult {
	res := SearchResult{Memories: []*Memory{}, History: []HistoryHit{}}
	words := tokens(query)
	if len(words) == 0 {
		return res
	}
	dir := projectDir(normPath(project))

	m.mu.Lock()
	defer m.mu.Unlock()
	for _, mem := range rank(m.allLocked(), query) {
		head := tokens(strings.TrimSuffix(mem.File, ".md") + " " + mem.Description)
		body := tokens(mem.Text)
		hit := false
		for w := range words {
			if head[w] || body[w] {
				hit = true
				break
			}
		}
		if !hit {
			break // ranked: the rest match nothing
		}
		res.Memories = append(res.Memories, mem)
	}
	for id, e := range m.stateLocked().Chats {
		if dir != "" && historyDirOf(e.File) != dir {
			continue
		}
		b, err := os.ReadFile(m.abs(e.File))
		if err != nil {
			continue
		}
		text := string(b)
		lower := strings.ToLower(text)
		score, first := 0, -1
		for w := range words {
			if n := strings.Count(lower, w); n > 0 {
				score += n
				if i := strings.Index(lower, w); first < 0 || i < first {
					first = i
				}
			}
		}
		if score == 0 {
			continue
		}
		res.History = append(res.History, HistoryHit{
			ChatID: id, Title: e.Title, Agent: e.Agent, Project: e.Project, File: e.File, Path: m.abs(e.File),
			Updated: e.Updated, Snippet: snippet(text, first), Score: score,
		})
	}
	sort.Slice(res.History, func(i, j int) bool {
		if res.History[i].Score != res.History[j].Score {
			return res.History[i].Score > res.History[j].Score
		}
		return res.History[i].Updated > res.History[j].Updated
	})
	if len(res.History) > maxSearchChats {
		res.History = res.History[:maxSearchChats]
	}
	return res
}

func snippet(text string, at int) string {
	if at < 0 {
		at = 0
	}
	start, end := at-80, at+160
	if start < 0 {
		start = 0
	}
	if end > len(text) {
		end = len(text)
	}
	// keep whole UTF-8 characters
	for start > 0 && start < len(text) && text[start]&0xC0 == 0x80 {
		start--
	}
	for end < len(text) && text[end]&0xC0 == 0x80 {
		end++
	}
	s := oneLine(text[start:end])
	if start > 0 {
		s = "…" + s
	}
	if end < len(text) {
		s += "…"
	}
	return s
}
