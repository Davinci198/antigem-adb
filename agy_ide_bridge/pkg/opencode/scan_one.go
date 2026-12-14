package opencode

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"
)

type scanOneRequest struct {
	ID      string `json:"id"`
	Kind    string `json:"kind"`
	BaseURL string `json:"base_url"`
	APIKey  string `json:"api_key"`
	Model   string `json:"model"`
}

type scanOneResult struct {
	OK        bool   `json:"ok"`
	Status    int    `json:"status"`
	LatencyMS int64  `json:"latency_ms"`
	Model     string `json:"model"`
	Reply     string `json:"reply"`
	Error     string `json:"error"`
}

func scanOneKind(kind string) error {
	switch kind {
	case "", KindOpenAI:
		return nil
	case KindAnthropic:
		return fmt.Errorf("endpoint speaks anthropic; only OpenAI-compatible routes can be probed")
	default:
		return fmt.Errorf("only OpenAI-compatible chat completions routes can be probed")
	}
}

// handleScanOne probes exactly one saved custom endpoint model; the app never needs the stored key.
func (m *Manager) handleScanOne(w http.ResponseWriter, r *http.Request) {
	var req scanOneRequest
	if err := json.NewDecoder(io.LimitReader(r.Body, 1<<20)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "invalid JSON"})
		return
	}
	if err := scanOneKind(req.Kind); err != nil {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
		return
	}
	base := strings.TrimRight(strings.TrimSpace(req.BaseURL), "/")
	model := strings.TrimSpace(req.Model)
	if (!strings.HasPrefix(base, "http://") && !strings.HasPrefix(base, "https://")) || model == "" {
		writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": "a valid base_url and model are required"})
		return
	}
	key := strings.TrimSpace(req.APIKey)
	if key == "" && req.ID != "" {
		m.provMu.Lock()
		list, err := m.loadProviders()
		m.provMu.Unlock()
		if err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": "could not read saved providers"})
			return
		}
		for _, p := range list {
			if p.ID == req.ID && strings.TrimRight(strings.TrimSpace(p.BaseURL), "/") == base && (p.Kind == "" || p.Kind == KindOpenAI) {
				key = p.APIKey
				break
			}
		}
	}
	payload, _ := json.Marshal(map[string]interface{}{
		"model": model, "max_tokens": 16,
		"messages": []map[string]string{{"role": "user", "content": "Reply OK"}},
	})
	ctx, cancel := context.WithTimeout(r.Context(), 45*time.Second)
	defer cancel()
	start := time.Now()
	result := scanOneResult{Model: model}
	hreq, err := http.NewRequestWithContext(ctx, http.MethodPost, base+"/chat/completions", bytes.NewReader(payload))
	if err == nil {
		hreq.Header.Set("Content-Type", "application/json")
		if key != "" {
			hreq.Header.Set("Authorization", "Bearer "+key)
		}
		var resp *http.Response
		resp, err = http.DefaultClient.Do(hreq)
		if err == nil {
			defer resp.Body.Close()
			result.Status = resp.StatusCode
			data, readErr := io.ReadAll(io.LimitReader(resp.Body, 64<<10))
			switch {
			case readErr != nil:
				result.Error = readErr.Error()
			case resp.StatusCode < 200 || resp.StatusCode >= 300:
				detail := strings.TrimSpace(string(data))
				if len(detail) > 200 {
					detail = detail[:200]
				}
				result.Error = fmt.Sprintf("HTTP %d: %s", resp.StatusCode, detail)
			default:
				var parsed struct {
					Choices []struct {
						Message struct {
							Content string `json:"content"`
						} `json:"message"`
					} `json:"choices"`
				}
				if json.Unmarshal(data, &parsed) != nil || len(parsed.Choices) == 0 {
					result.Error = "the endpoint did not return a chat completion"
				} else {
					result.OK = true
					result.Reply = parsed.Choices[0].Message.Content
				}
			}
		}
	}
	if err != nil {
		result.Error = err.Error()
	}
	result.LatencyMS = time.Since(start).Milliseconds()
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "result": result})
}
