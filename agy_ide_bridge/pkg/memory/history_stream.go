package memory

import (
	"bufio"
	"bytes"
	"encoding/json"
	"errors"
	"net/http"
	"os"
	"path/filepath"
)

// Large uploads contain one metadata record, then one JSON record per
// message and a final null. Validate the entire request before changing
// a history file or applying memory blocks. The temporary file stores
// only text, in order. Small syncs never need it.
type turnSpool struct {
	f   *os.File
	err error
}

func (t Turn) content() string {
	if t.spool == nil {
		return t.Text
	}
	b := make([]byte, t.length)
	if _, err := t.spool.f.ReadAt(b, t.offset); err != nil {
		t.spool.err = err
		return ""
	}
	return string(b)
}

func (m *Manager) streamSync(w http.ResponseWriter, r *http.Request) (SyncResult, error) {
	var req SyncRequest
	var empty SyncResult
	dir := filepath.Dir(m.statePath)
	if err := os.MkdirAll(dir, 0700); err != nil {
		return empty, err
	}
	f, err := os.CreateTemp(dir, "antigem-sync-*")
	if err != nil {
		return empty, err
	}
	// Unlink where supported so process death cannot leave chat text behind.
	if err := os.Remove(f.Name()); err != nil {
		defer os.Remove(f.Name())
	}
	defer f.Close()
	spool := &turnSpool{f: f}
	out := bufio.NewWriterSize(f, 64<<10)
	in := bufio.NewScanner(http.MaxBytesReader(w, r.Body, 256<<20))
	in.Buffer(make([]byte, 64<<10), 16<<20)
	if !in.Scan() || len(in.Bytes()) > 64<<10 || json.Unmarshal(in.Bytes(), &req) != nil || len(req.Turns) != 0 || !req.History {
		return empty, errors.New("invalid history header")
	}
	done := false
	var offset int64
	for in.Scan() {
		if done {
			return empty, errors.New("trailing data after history")
		}
		if bytes.Equal(in.Bytes(), []byte("null")) {
			done = true
			continue
		}
		var t Turn
		if err = json.Unmarshal(in.Bytes(), &t); err != nil {
			return empty, err
		}
		if len(req.Turns) >= 200000 || len(t.ID) > 1024 || (t.Role != "assistant" && t.Role != "user" && t.Role != "summary") {
			return empty, errors.New("invalid or oversized history record")
		}
		t.spool, t.offset, t.length = spool, offset, len(t.Text)
		if _, err = out.WriteString(t.Text); err != nil {
			return empty, err
		}
		offset += int64(t.length)
		t.Text = ""
		req.Turns = append(req.Turns, t)
	}
	if err = in.Err(); err != nil {
		return empty, err
	}
	if !done || len(req.Turns) == 0 {
		return empty, errors.New("incomplete history upload")
	}
	if err = out.Flush(); err != nil {
		return empty, err
	}
	if err = r.Context().Err(); err != nil {
		return empty, err
	}
	req.tail = r.URL.Query().Get("tail") == "1"
	return m.Sync(req)
}
