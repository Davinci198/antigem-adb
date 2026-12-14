package memory

import (
	"bytes"
	"encoding/json"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
)

func snapshot(id, prompts string) SyncRequest {
	r := SyncRequest{ChatID: id, Agent: "codex", Title: "New chat", History: true}
	for _, c := range prompts {
		r.Turns = append(r.Turns, Turn{Role: "user", ID: string(c), Text: "question-" + string(c)}, Turn{Role: "assistant", Text: "answer-" + string(c)})
	}
	return r
}

func saved(t *testing.T, m *Manager, req SyncRequest) SyncResult {
	t.Helper()
	res, err := m.Sync(req)
	if err != nil {
		t.Fatal(err)
	}
	return res
}

func TestSeparateSimilarHistoryNames(t *testing.T) {
	m, _ := setup(t)
	a, b := "01a24fbc-7086", "01a24fbc-7333"
	first := saved(t, m, snapshot(a, "A"))
	second := saved(t, m, snapshot(b, "B"))
	if first.HistoryFile == second.HistoryFile {
		t.Fatal("collision")
	}
	if err := m.DeleteHistory(a); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(read(t, m.abs(second.HistoryFile)), "answer-B") {
		t.Fatal("lost second chat")
	}
}

func TestEditedBranchKeepsDivergence(t *testing.T) {
	m, _ := setup(t)
	saved(t, m, snapshot("edit", "AB"))
	if _, err := m.HistorySave("edit", "# Notes\nKeep this"); err != nil {
		t.Fatal(err)
	}
	saved(t, m, snapshot("edit", "AXC"))
	saved(t, m, snapshot("edit", "AXC"))
	_, body, err := m.HistoryGet("edit")
	if err != nil || !strings.Contains(body, "Keep this") || strings.Contains(body, "answer-A") || strings.Count(body, "answer-X") != 1 || strings.Count(body, "answer-C") != 1 {
		t.Fatal(body, err)
	}
}

func TestStaleSnapshotsAndRewind(t *testing.T) {
	m, _ := setup(t)
	old := snapshot("old", "A")
	rev := saved(t, m, old).Revision
	newer := saved(t, m, snapshot("old", "AB"))
	if _, err := m.Sync(old); err == nil {
		t.Fatal("accepted stale prefix")
	}
	old.Rewind = true
	old.Revision = rev
	if _, err := m.Sync(old); err == nil {
		t.Fatal("accepted obsolete revision")
	}
	if !strings.Contains(read(t, m.abs(newer.HistoryFile)), "answer-B") {
		t.Fatal("lost B")
	}
	old.Revision = newer.Revision
	saved(t, m, old)
	if strings.Contains(read(t, m.abs(newer.HistoryFile)), "answer-B") {
		t.Fatal("rewind failed")
	}
}

func TestStateFailureThenRetry(t *testing.T) {
	home := t.TempDir()
	m := NewManager(home)
	if err := os.MkdirAll(m.statePath+".tmp", 0700); err != nil {
		t.Fatal(err)
	}
	req := snapshot("retry", "A")
	if _, err := m.Sync(req); err == nil {
		t.Fatal("expected write failure")
	}
	if err := os.Remove(m.statePath + ".tmp"); err != nil {
		t.Fatal(err)
	}
	saved(t, m, req)
	if len(NewManager(home).HistoryList()) != 1 {
		t.Fatal("retry silently lost history")
	}
}

func TestReplaceLatestAndRenameWithoutSnapshot(t *testing.T) {
	home := t.TempDir()
	m := NewManager(home)
	first := saved(t, m, snapshot("new", "AB"))
	state := read(t, m.statePath)
	tail := snapshot("new", "BC")
	tail.Title = "renamed"
	tail.tail = true
	tail.Turns[1].Text = "corrected"
	offer := saved(t, m, tail)
	if !offer.Replace || !offer.NeedFull {
		t.Fatal(offer)
	}
	tail.Revision = offer.Revision
	if res := saved(t, m, tail); res.NeedFull {
		t.Fatal(res)
	}
	if read(t, m.statePath) != state {
		t.Fatal("rewrote shared state")
	}
	m = NewManager(home)
	tail.Revision = ""
	if res := saved(t, m, tail); res.NeedFull {
		t.Fatal(res)
	}
	body := read(t, m.abs(first.HistoryFile))
	if !strings.HasPrefix(body, "# renamed\n") || !strings.Contains(body, "answer-A") || strings.Contains(body, "answer-B") || strings.Count(body, "corrected") != 1 || strings.Count(body, "answer-C") != 1 {
		t.Fatal(body)
	}
}

func TestStreamSyncRejectsPartialAndSavesComplete(t *testing.T) {
	m, _ := setup(t)
	r := snapshot("stream", "AB")
	turns := r.Turns
	r.Turns = nil
	var buf bytes.Buffer
	enc := json.NewEncoder(&buf)
	enc.Encode(r)
	for _, turn := range turns {
		enc.Encode(turn)
	}
	send := func() bool {
		w := httptest.NewRecorder()
		m.ServeHTTP(w, httptest.NewRequest("POST", "/api/memory/sync-stream", bytes.NewReader(buf.Bytes())))
		return strings.Contains(w.Body.String(), `"success":true`)
	}
	if send() || len(m.HistoryList()) != 0 {
		t.Fatal("truncated stream accepted")
	}
	buf.WriteString("null\n")
	if !send() || !send() {
		t.Fatal("stream rejected")
	}
	_, body, err := m.HistoryGet("stream")
	if err != nil || strings.Count(body, "answer-B") != 1 {
		t.Fatal(body, err)
	}
}

func TestLegacySharedHistorySplitsOnLoad(t *testing.T) {
	home := t.TempDir()
	m := NewManager(home)
	saved(t, m, snapshot("a", "A"))
	saved(t, m, snapshot("b", "B"))
	m.st.Chats["a"].File = m.st.Chats["b"].File
	if err := m.saveStateLocked(); err != nil {
		t.Fatal(err)
	}
	m = NewManager(home)
	list := m.HistoryList()
	if len(list) != 2 || list[0].File == list[1].File {
		t.Fatal("shared history did not split")
	}
	m = NewManager(home)
	saved(t, m, snapshot("a", "A"))
	saved(t, m, snapshot("b", "B"))
	_, body, err := m.HistoryGet("a")
	if err != nil || !strings.Contains(body, "answer-A") || strings.Contains(body, "answer-B") {
		t.Fatal(body, err)
	}
	if err = m.DeleteHistory("a"); err != nil {
		t.Fatal(err)
	}
	_, body, err = m.HistoryGet("b")
	if err != nil || !strings.Contains(body, "answer-B") {
		t.Fatal(body, err)
	}
}

func TestJournalRecoversAfterTornFirstRecord(t *testing.T) {
	home := t.TempDir()
	m := NewManager(home)
	saved(t, m, snapshot("j", "A"))
	if err := os.WriteFile(m.statePath+".log", []byte("{"), 0600); err != nil {
		t.Fatal(err)
	}
	m = NewManager(home)
	saved(t, m, snapshot("j", "AB"))
	m = NewManager(home)
	req := snapshot("j", "BC")
	req.tail = true
	if saved(t, m, req).NeedFull {
		t.Fatal("lost cursor after torn journal")
	}
}
