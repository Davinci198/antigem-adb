package claude

import (
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
)

type mcpDeviceIDRequest struct {
	Name     string `json:"name"`
	Scope    string `json:"scope"`
	Cwd      string `json:"cwd"`
	URL      string `json:"url"`
	DeviceID string `json:"deviceId"`
}

func (m *Manager) handleMcpDeviceID(w http.ResponseWriter, r *http.Request) {
	var req mcpDeviceIDRequest
	if err := json.NewDecoder(io.LimitReader(r.Body, 1<<16)).Decode(&req); err != nil ||
		!safeNameRe.MatchString(req.Name) || req.URL == "" ||
		req.DeviceID == "" || strings.ContainsAny(req.DeviceID, "\r\n\x00") {
		writeJSON(w, http.StatusBadRequest, map[string]any{"success": false, "error": "a valid server name, URL and device ID are required"})
		return
	}
	if err := m.updateMcpDeviceID(req); err != nil {
		writeJSON(w, http.StatusOK, map[string]any{"success": false, "error": err.Error()})
		return
	}
	m.invalidateCaches()
	writeJSON(w, http.StatusOK, map[string]any{"success": true})
}

// Update the original entry without running 'mcp remove' or changing Claude's disabled-server policy.
func (m *Manager) updateMcpDeviceID(req mcpDeviceIDRequest) error {
	m.mcpMu.Lock()
	defer m.mcpMu.Unlock()

	cwd := req.Cwd
	if cwd == "" {
		cwd = m.HomeDir
	}
	cwd = filepath.Clean(cwd)
	path := filepath.Join(m.HomeDir, ".claude.json")
	switch req.Scope {
	case "user":
	case "local", "project":
		if !filepath.IsAbs(cwd) {
			return errors.New("the MCP server's project folder is required")
		}
		if req.Scope == "project" {
			path = filepath.Join(cwd, ".mcp.json")
		}
	default:
		return errors.New("this MCP server's scope cannot be edited")
	}

	// Keep symlinks in place and avoid creating a new config if the server was removed after opening the editor.
	path, err := filepath.EvalSymlinks(path)
	if err != nil {
		return err
	}
	file, err := os.Open(path)
	if err != nil {
		return err
	}
	var root map[string]any
	decoder := json.NewDecoder(file)
	decoder.UseNumber()
	err = decoder.Decode(&root)
	file.Close()
	if err != nil {
		return errors.New("could not read the MCP server's config")
	}

	config := root
	if req.Scope == "local" {
		projects, _ := root["projects"].(map[string]any)
		config, _ = projects[cwd].(map[string]any)
		if config == nil {
			if realCwd, err := filepath.EvalSymlinks(cwd); err == nil {
				config, _ = projects[realCwd].(map[string]any)
			}
		}
	}
	servers, _ := config["mcpServers"].(map[string]any)
	server, _ := servers[req.Name].(map[string]any)
	if server == nil || server["url"] != req.URL {
		return errors.New("this MCP server changed. Refresh the server list and try again")
	}
	headers, _ := server["headers"].(map[string]any)
	if headers == nil {
		headers = make(map[string]any)
		server["headers"] = headers
	}
	for name := range headers {
		if strings.EqualFold(name, "X-Device-Id") {
			delete(headers, name)
		}
	}
	headers["X-Device-Id"] = req.DeviceID

	// A temporary file in the same directory keeps the update atomic and the key private.
	tmp, err := os.CreateTemp(filepath.Dir(path), ".antigem-mcp-*")
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	encoder := json.NewEncoder(tmp)
	encoder.SetIndent("", "  ")
	err = encoder.Encode(root)
	if closeErr := tmp.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		return err
	}
	return os.Rename(tmp.Name(), path)
}
