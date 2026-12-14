package opencode

import (
	"net/http"
	"testing"
)

func TestScanOneKindGate(t *testing.T) {
	for _, kind := range []string{"", KindOpenAI} {
		if err := scanOneKind(kind); err != nil {
			t.Errorf("kind %q should be probeable: %v", kind, err)
		}
	}
	if err := scanOneKind(KindAnthropic); err == nil {
		t.Fatal("anthropic must not be probed")
	}
	if err := scanOneKind(KindOpenAIResponses); err == nil {
		t.Fatal("responses-only endpoints must not be sent chat completions")
	}
}

func TestScanOneAnthropicRouteRefused(t *testing.T) {
	m := NewManager(t.TempDir(), t.TempDir(), "")
	res := doJSON(t, m, http.MethodPost, "/api/opencode/custom-providers/scan-one",
		`{"kind":"anthropic","base_url":"ftp://invalid","model":"claude"}`)
	if res["success"] != false || res["error"] != "endpoint speaks anthropic; only OpenAI-compatible routes can be probed" {
		t.Fatalf("anthropic must be refused by the protocol gate: %v", res)
	}
	res = doJSON(t, m, http.MethodPost, "/api/opencode/custom-providers/scan-one",
		`{"kind":"openai","base_url":"ftp://invalid","model":"test"}`)
	if res["success"] != false || res["error"] != "a valid base_url and model are required" {
		t.Fatalf("openai must pass the protocol gate before URL validation: %v", res)
	}
}
