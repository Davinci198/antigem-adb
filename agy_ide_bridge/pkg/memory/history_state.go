package memory

import (
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
)

// An append changes only one chat. Bound replay on startup and compact
// into the regular state file when other state changes or after 128 saves.
type chatUpdate struct {
	ID    string
	Entry *chatEntry
}

func (m *Manager) loadJournalLocked() {
	m.journalCount = 0
	f, err := os.Open(m.statePath + ".log")
	if err != nil {
		return
	}
	defer f.Close()
	dec := json.NewDecoder(f)
	for {
		var u chatUpdate
		if err := dec.Decode(&u); err != nil {
			if err != io.EOF {
				m.dirty = true
				m.journalCount++ // compact even a torn first record
			}
			return
		}
		m.journalCount++
		if current := m.st.Chats[u.ID]; current != nil && u.Entry != nil && current.Updated < u.Entry.Updated {
			m.st.Chats[u.ID] = u.Entry
		}
	}
}

func (m *Manager) saveChatLocked(id string) error {
	if m.dirty || m.journalCount >= 127 {
		return m.saveStateLocked()
	}
	path := m.statePath + ".log"
	f, err := os.OpenFile(path, os.O_WRONLY|os.O_APPEND|os.O_CREATE, 0600)
	if err != nil {
		m.dirty = true
		return err
	}
	m.journalCount++
	err = json.NewEncoder(f).Encode(chatUpdate{id, m.st.Chats[id]})
	if err == nil {
		err = f.Sync()
	}
	if closeErr := f.Close(); err == nil {
		err = closeErr
	}
	m.dirty = err != nil
	return err
}

func revision(e *chatEntry) string {
	if e == nil {
		return "new"
	}
	return fmt.Sprintf("%d-%s", e.Updated, e.Digest)
}

func (m *Manager) unusedPathLocked(rel, id string) string {
	base := strings.TrimSuffix(rel, ".md")
	for n := 0; ; n++ {
		candidate := rel
		if n > 0 {
			candidate = fmt.Sprintf("%s-%x-%d.md", base, sha256.Sum256([]byte(id)), n)
		}
		if _, err := os.Lstat(m.abs(candidate)); err != nil {
			return candidate
		}
	}
}

func (m *Manager) splitSharedHistoryLocked() {
	seen := make(map[string]*chatEntry, len(m.st.Chats))
	migrated := false
	for id, e := range m.st.Chats {
		if e == nil {
			continue
		}
		other := seen[e.File]
		if other == nil {
			seen[e.File] = e
			continue
		}
		src := e.File
		dst := m.unusedPathLocked(src, id)
		if dst == src {
			// Even if the legacy file was deleted, do not reuse its path.
			dst = m.unusedPathLocked(strings.TrimSuffix(src, ".md")+fmt.Sprintf("-%.12x.md", sha256.Sum256([]byte(id))), id)
		} else if err := copyHistory(m.abs(src), m.abs(dst)); err != nil {
			// Disk full must not disable unrelated chats.
			if m.shared == nil {
				m.shared = map[string]bool{}
			}
			m.shared[src] = true
			continue
		}
		e.File = dst
		// The surviving Markdown can belong to either chat. Restore
		// unedited copies from their own sources at the next sync.
		for _, entry := range []*chatEntry{e, other} {
			if !entry.Edited {
				entry.Digest, entry.Anchor = "", ""
			}
		}
		migrated = true
	}
	if migrated {
		m.dirty = true
		_ = m.saveStateLocked()
	}
}

func copyHistory(src, dst string) error {
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()
	if err = os.MkdirAll(filepath.Dir(dst), 0700); err != nil {
		return err
	}
	f, err := os.OpenFile(dst, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	_, err = io.Copy(f, in)
	if err == nil {
		err = f.Sync()
	}
	if cerr := f.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		_ = os.Remove(dst)
	}
	return err
}
