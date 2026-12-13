package claude

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestMcpDeviceIDUpdatesOnlyTheSelectedScope(t *testing.T) {
	const serverURL = "http://127.0.0.1:8767/browser"
	const entry = `{"type":"http","url":"` + serverURL + `","headers":{"x-device-id":"old","X-Other":"keep"},"timeout":120}`
	home := t.TempDir()
	project := t.TempDir()
	globalPath := filepath.Join(home, ".claude.json")
	projectPath := filepath.Join(project, ".mcp.json")
	global := `{"mcpServers":{"browser":` + entry + `},"projects":{` + string(mustJSON(t, project)) + `:{"mcpServers":{"browser":` + entry + `}}},"other":true}`
	if err := os.WriteFile(globalPath, []byte(global), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(projectPath, []byte(`{"mcpServers":{"browser":`+entry+`}}`), 0600); err != nil {
		t.Fatal(err)
	}
	m := &Manager{HomeDir: home}
	if err := m.setMcpTurnedOff("browser", true); err != nil {
		t.Fatal(err)
	}

	for _, scope := range []string{"local", "project", "user"} {
		req := mcpDeviceIDRequest{Name: "browser", Scope: scope, Cwd: project, URL: serverURL, DeviceID: scope + "-current"}
		r := httptest.NewRequest(http.MethodPost, "/api/claude/mcp/device-id", strings.NewReader(string(mustJSON(t, req))))
		w := httptest.NewRecorder()
		m.ServeHTTP(w, r)
		if w.Code != http.StatusOK || !strings.Contains(w.Body.String(), `"success":true`) {
			t.Fatalf("repair for %s: %d %s", scope, w.Code, w.Body)
		}
	}

	checkEntry := func(value any, scope string) {
		t.Helper()
		entry, ok := value.(map[string]any)
		if !ok {
			t.Fatalf("%s: entry is missing", scope)
		}
		headers, _ := entry["headers"].(map[string]any)
		if entry["timeout"] != float64(120) || len(headers) != 2 || headers["X-Other"] != "keep" || headers["X-Device-Id"] != scope+"-current" {
			t.Fatalf("%s: %+v", scope, entry)
		}
	}
	readConfig := func(path string) map[string]any {
		t.Helper()
		data, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		var config map[string]any
		if err := json.Unmarshal(data, &config); err != nil {
			t.Fatal(err)
		}
		return config
	}
	root := readConfig(globalPath)
	checkEntry(root["mcpServers"].(map[string]any)["browser"], "user")
	local := root["projects"].(map[string]any)[project].(map[string]any)
	checkEntry(local["mcpServers"].(map[string]any)["browser"], "local")
	checkEntry(readConfig(projectPath)["mcpServers"].(map[string]any)["browser"], "project")
	if root["other"] != true || !m.turnedOffMcp()["browser"] {
		t.Fatal("repair changed settings outside the MCP entry")
	}

	before, err := os.ReadFile(globalPath)
	if err != nil {
		t.Fatal(err)
	}
	err = m.updateMcpDeviceID(mcpDeviceIDRequest{Name: "browser", Scope: "user", URL: "http://example.test/mcp", DeviceID: "new"})
	after, readErr := os.ReadFile(globalPath)
	if err == nil || readErr != nil || string(before) != string(after) {
		t.Fatalf("changed server should be rejected without rewriting its config: %v, %v", err, readErr)
	}
}

func mustJSON(t *testing.T, value any) []byte {
	t.Helper()
	data, err := json.Marshal(value)
	if err != nil {
		t.Fatal(err)
	}
	return data
}
