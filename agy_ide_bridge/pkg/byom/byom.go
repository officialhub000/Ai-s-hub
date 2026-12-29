// Package byom is Ai'sHub's built-in "bring your own model" gateway — the
// in-app equivalent of running a separate local BYOM proxy on a PC:
//
//   - the user registers an OpenAI-compatible provider once (name, base URL, API
//     key) from Settings -> Antigravity -> Free Ai models;
//   - the bridge fetches the provider's models, keeps the chat/coding/reasoning
//     ones (embeddings, images, speech and the like are skipped, at most 150),
//     and can test them with one tiny chat each;
//   - the registered models are then served back on a loopback gateway
//     (/api/byom/gateway/v1/models + /chat/completions, OpenAI shapes), which
//     Antigravity chats stream through from the normal model picker.
//
// The API key is stored once in ~/.aishub/byom/providers.json (0600) and is
// never returned by any endpoint (only a masked hint) and never logged: every
// error string this package builds has the key stripped out of it.
package byom

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

// maxModels caps how many of a provider's models get registered (the picker
// has to stay usable on a phone).
const maxModels = 150

// Model is one registered model of a provider.
type Model struct {
	ID            string `json:"id"`
	Name          string `json:"name,omitempty"`
	Reasoning     bool   `json:"reasoning,omitempty"`
	Images        bool   `json:"images,omitempty"`
	ContextLength int64  `json:"context_length,omitempty"`
	// Detected says where the capabilities were inferred from ("endpoint");
	// only set on fetch-models answers, never stored.
	Detected string `json:"detected,omitempty"`
}

// storedProvider is the on-disk form (providers.json). APIKey is written to
// that file only; the JSON tag exists for the file, and views never carry it.
type storedProvider struct {
	ID      string            `json:"id"`
	Name    string            `json:"name"`
	BaseURL string            `json:"base_url"`
	APIKey  string            `json:"api_key,omitempty"`
	Headers map[string]string `json:"headers,omitempty"`
	Models  []Model           `json:"models"`
}

// ProviderView is what the API returns: everything except the key itself.
type ProviderView struct {
	ID         string            `json:"id"`
	Name       string            `json:"name"`
	BaseURL    string            `json:"base_url"`
	HasAPIKey  bool              `json:"has_api_key"`
	APIKeyHint string            `json:"api_key_hint,omitempty"`
	Headers    map[string]string `json:"headers,omitempty"`
	Models     []Model           `json:"models"`
}

func (p storedProvider) view() ProviderView {
	hint := ""
	if len(p.APIKey) > 4 {
		hint = "•••" + p.APIKey[len(p.APIKey)-4:]
	} else if p.APIKey != "" {
		hint = "•••"
	}
	models := p.Models
	if models == nil {
		models = []Model{}
	}
	return ProviderView{
		ID:         p.ID,
		Name:       p.Name,
		BaseURL:    p.BaseURL,
		HasAPIKey:  p.APIKey != "",
		APIKeyHint: hint,
		Headers:    p.Headers,
		Models:     models,
	}
}

// Manager serves /api/byom/* on the bridge mux (behind the bridge token, like
// every other /api path).
type Manager struct {
	home      string
	workspace string // default workspace of the agent tools (with the chat's own workspace)
	client    *http.Client // model fetching and testing: bounded waits
	gateway   *http.Client // chat proxying: streaming, no total deadline
	mu        sync.RWMutex
	providers []storedProvider
}

// NewManager loads the registered providers from ~/.aishub/byom/providers.json.
func NewManager(home, workspace string) *Manager {
	m := &Manager{
		home:      home,
		workspace: workspace,
		client:    &http.Client{Timeout: 60 * time.Second},
		gateway:   &http.Client{},
	}
	m.load()
	return m
}

func (m *Manager) filePath() string {
	return filepath.Join(m.home, ".aishub", "byom", "providers.json")
}

func (m *Manager) load() {
	data, err := os.ReadFile(m.filePath())
	if err != nil {
		return
	}
	var list []storedProvider
	if json.Unmarshal(data, &list) != nil {
		return
	}
	m.providers = list
}

// saveLocked persists the providers (caller holds m.mu). The file holds API
// keys, so it is 0600 inside a 0700 directory, written via a temp file +
// rename so a crash mid-write cannot leave a half key file behind.
func (m *Manager) saveLocked() error {
	dir := filepath.Dir(m.filePath())
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	data, err := json.MarshalIndent(m.providers, "", "  ")
	if err != nil {
		return err
	}
	tmp := m.filePath() + ".tmp"
	if err := os.WriteFile(tmp, data, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, m.filePath())
}

func (m *Manager) find(id string) (storedProvider, bool) {
	m.mu.RLock()
	defer m.mu.RUnlock()
	for _, p := range m.providers {
		if p.ID == id {
			return p, true
		}
	}
	return storedProvider{}, false
}

func (m *Manager) snapshot() []storedProvider {
	m.mu.RLock()
	defer m.mu.RUnlock()
	out := make([]storedProvider, len(m.providers))
	copy(out, m.providers)
	return out
}

// slugify makes a provider id out of a display name ("Free Ai" -> "free-ai").
func slugify(s string) string {
	s = strings.ToLower(s)
	var b strings.Builder
	lastDash := true
	for _, r := range s {
		switch {
		case r >= 'a' && r <= 'z' || r >= '0' && r <= '9':
			b.WriteRune(r)
			lastDash = false
		default:
			if !lastDash {
				b.WriteByte('-')
				lastDash = true
			}
		}
	}
	out := strings.Trim(b.String(), "-")
	if out == "" {
		return "provider"
	}
	return out
}

func writeJSON(w http.ResponseWriter, code int, v interface{}) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	enc := json.NewEncoder(w)
	enc.SetEscapeHTML(false)
	_ = enc.Encode(v)
}

func fail(w http.ResponseWriter, msg string) {
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": msg})
}

func decodeBody(r *http.Request, v interface{}) error {
	defer r.Body.Close()
	return json.NewDecoder(io.LimitReader(r.Body, 1<<20)).Decode(v)
}

// stripKey makes sure an upstream error can never echo the provider's key back.
func stripKey(s, key string) string {
	if key == "" {
		return s
	}
	return strings.ReplaceAll(s, key, "***")
}

func snippet(b []byte, key string, max int) string {
	s := strings.Join(strings.Fields(string(b)), " ")
	s = stripKey(s, key)
	if len(s) > max {
		s = s[:max] + "…"
	}
	return s
}

// ---- model fetching / filtering -------------------------------------------

// isChatModel reports whether an upstream model id looks like a chat model
// (as opposed to an embedding, image, speech or ranking model).
func isChatModel(id string) bool {
	low := strings.ToLower(id)
	// never register a model literally called "fusion": it is another tool's
	// router alias, not a model of this provider
	if low == "fusion" {
		return false
	}
	skip := []string{
		"embedding", "embed-", "embed_", "tts", "text-to-speech", "speech",
		"whisper", "audio", "transcri", "moderation", "rerank",
		"dall-e", "dalle", "stable-diffusion", "text-to-image",
	}
	for _, s := range skip {
		if strings.Contains(low, s) {
			return false
		}
	}
	// image-generation models usually carry "image" without being chats;
	// vision-capable chat models keep working through their chat/instruct ids
	if strings.Contains(low, "image") && !strings.Contains(low, "chat") &&
		!strings.Contains(low, "instruct") && !strings.Contains(low, "vision") {
		return false
	}
	return true
}

func looksReasoning(id string) bool {
	low := strings.ToLower(id)
	for _, s := range []string{"think", "reason", "qwq", "deepseek-r", "-r1"} {
		if strings.Contains(low, s) {
			return true
		}
	}
	// OpenAI's reasoning line: o1 / o3 / o4 followed by end or a dash/digit
	for i := 0; i+1 < len(low); i++ {
		if low[i] == 'o' && low[i+1] >= '1' && low[i+1] <= '4' {
			before := i == 0 || low[i-1] == '-' || low[i-1] == '/' || low[i-1] == '_'
			afterIdx := i + 2
			after := afterIdx >= len(low) || low[afterIdx] == '-' || low[afterIdx] == '_' || low[afterIdx] == '.'
			if before && after {
				return true
			}
		}
	}
	return false
}

func looksImages(id string) bool {
	low := strings.ToLower(id)
	for _, s := range []string{"vision", "gpt-4o", "gpt-4.1", "gemini", "claude", "llava", "-vl", "vl-", "multimodal", "pixtral", "internvl", "gpt-5"} {
		if strings.Contains(low, s) {
			return true
		}
	}
	return false
}

type upstreamModel struct {
	ID               string `json:"id"`
	Name             string `json:"name"`
	ContextLength    int64  `json:"context_length"`
	MaxContextLength int64  `json:"max_context_length"`
}

// fetchUpstreamModels lists a provider's models (GET {base}/models) and keeps
// the chat ones, capped at maxModels, in the provider's own order. The second
// result is the ids that were skipped as non-chat models.
func (m *Manager) fetchUpstreamModels(baseURL, key string, headers map[string]string) ([]Model, []string, error) {
	baseURL = strings.TrimRight(strings.TrimSpace(baseURL), "/")
	if !strings.HasPrefix(baseURL, "http://") && !strings.HasPrefix(baseURL, "https://") {
		return nil, nil, fmt.Errorf("base URL must start with http:// or https://")
	}
	req, err := http.NewRequest(http.MethodGet, baseURL+"/models", nil)
	if err != nil {
		return nil, nil, err
	}
	req.Header.Set("Accept", "application/json")
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	if key != "" {
		req.Header.Set("Authorization", "Bearer "+key)
	}
	resp, err := m.client.Do(req)
	if err != nil {
		return nil, nil, fmt.Errorf("could not reach %s: %v", baseURL, stripKey(err.Error(), key))
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
	if resp.StatusCode != http.StatusOK {
		return nil, nil, fmt.Errorf("%s answered HTTP %d: %s", baseURL, resp.StatusCode, snippet(body, key, 240))
	}
	var parsed struct {
		Data []upstreamModel `json:"data"`
	}
	if err := json.Unmarshal(body, &parsed); err != nil {
		return nil, nil, fmt.Errorf("%s answered, but its model list was not readable: %v", baseURL, err)
	}
	if len(parsed.Data) == 0 {
		return nil, nil, fmt.Errorf("%s returned no models", baseURL)
	}
	var kept []Model
	var skipped []string
	for _, um := range parsed.Data {
		id := strings.TrimSpace(um.ID)
		if id == "" {
			continue
		}
		if !isChatModel(id) {
			skipped = append(skipped, id)
			continue
		}
		if len(kept) >= maxModels {
			skipped = append(skipped, id)
			continue
		}
		ctxLen := um.ContextLength
		if um.MaxContextLength > ctxLen {
			ctxLen = um.MaxContextLength
		}
		kept = append(kept, Model{
			ID:            id,
			Name:          strings.TrimSpace(um.Name),
			Reasoning:     looksReasoning(id),
			Images:        looksImages(id),
			ContextLength: ctxLen,
			Detected:      "endpoint",
		})
	}
	if skipped == nil {
		skipped = []string{}
	}
	return kept, skipped, nil
}

// testOneModel sends one tiny chat to a model and reports whether it answered.
func (m *Manager) testOneModel(baseURL, key string, headers map[string]string, modelID string) (bool, string, int64) {
	payload, _ := json.Marshal(map[string]interface{}{
		"model": modelID,
		"messages": []map[string]string{
			{"role": "user", "content": "Say OK."},
		},
		"max_tokens": 8,
	})
	client := &http.Client{Timeout: 30 * time.Second}
	req, err := http.NewRequest(http.MethodPost, strings.TrimRight(baseURL, "/")+"/chat/completions", bytes.NewReader(payload))
	if err != nil {
		return false, err.Error(), 0
	}
	req.Header.Set("Content-Type", "application/json")
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	if key != "" {
		req.Header.Set("Authorization", "Bearer "+key)
	}
	start := time.Now()
	resp, err := client.Do(req)
	latency := time.Since(start).Milliseconds()
	if err != nil {
		return false, stripKey(err.Error(), key), latency
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 8192))
	if resp.StatusCode == http.StatusOK {
		return true, "", latency
	}
	return false, fmt.Sprintf("HTTP %d: %s", resp.StatusCode, snippet(body, key, 200)), latency
}

// cleanModelIDs dedupes a user-supplied model id list, drops "fusion" and
// caps the count.
func cleanModelIDs(ids []string) []string {
	seen := map[string]bool{}
	var out []string
	for _, id := range ids {
		id = strings.TrimSpace(id)
		if id == "" || seen[id] || strings.EqualFold(id, "fusion") {
			continue
		}
		seen[id] = true
		out = append(out, id)
		if len(out) >= maxModels {
			break
		}
	}
	return out
}

// ---- HTTP surface ----------------------------------------------------------

// ServeHTTP routes /api/byom/* (the mux strips nothing; paths are matched in
// full after the prefix).
func (m *Manager) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	rest := strings.TrimPrefix(r.URL.Path, "/api/byom/")
	switch {
	case rest == "providers":
		switch r.Method {
		case http.MethodGet:
			m.listProviders(w, r)
		case http.MethodPost:
			m.saveProvider(w, r, "")
		default:
			fail(w, "method not allowed")
		}
	case strings.HasPrefix(rest, "providers/"):
		id := strings.TrimPrefix(rest, "providers/")
		switch r.Method {
		case http.MethodPut, http.MethodPost:
			m.saveProvider(w, r, id)
		case http.MethodDelete:
			m.deleteProvider(w, r, id)
		default:
			fail(w, "method not allowed")
		}
	case rest == "fetch-models" && r.Method == http.MethodPost:
		m.fetchModels(w, r)
	case rest == "test" && r.Method == http.MethodPost:
		m.testModels(w, r)
	case rest == "doctor" && r.Method == http.MethodGet:
		m.doctor(w, r)
	case rest == "agent" && r.Method == http.MethodPost:
		m.runAgent(w, r)
	case rest == "gateway/v1/models" && r.Method == http.MethodGet:
		m.gatewayModels(w, r)
	case rest == "gateway/v1/chat/completions" && r.Method == http.MethodPost:
		m.gatewayChat(w, r)
	default:
		writeJSON(w, http.StatusNotFound, map[string]interface{}{"success": false, "error": "not found"})
	}
}

func (m *Manager) listProviders(w http.ResponseWriter, r *http.Request) {
	views := []ProviderView{}
	for _, p := range m.snapshot() {
		views = append(views, p.view())
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "providers": views})
}

type providerRequest struct {
	ID      string            `json:"id"`
	Name    string            `json:"name"`
	BaseURL string            `json:"base_url"`
	APIKey  string            `json:"api_key"`
	Headers map[string]string `json:"headers"`
	Models  []Model           `json:"models"`
	ModelIDs []string          `json:"model_ids"`
}

// saveProvider registers (or updates, idempotently) a provider. The id comes
// from the URL when present, else from the body, else from the name's slug.
// A blank api_key keeps the stored one; "-" clears it. When no models are
// supplied they are fetched from the provider. The fetch runs unlocked (it
// can take seconds); only the persist at the end holds the lock.
func (m *Manager) saveProvider(w http.ResponseWriter, r *http.Request, urlID string) {
	var req providerRequest
	if err := decodeBody(r, &req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "bad request body"})
		return
	}
	id := urlID
	if id == "" {
		id = req.ID
	}
	if id == "" {
		id = slugify(req.Name)
	}
	p, exists := m.find(id)
	if !exists {
		p = storedProvider{ID: id}
	}
	if strings.TrimSpace(req.Name) != "" {
		p.Name = strings.TrimSpace(req.Name)
	}
	if p.Name == "" {
		p.Name = id
	}
	if b := strings.TrimRight(strings.TrimSpace(req.BaseURL), "/"); b != "" {
		p.BaseURL = b
	}
	if req.Headers != nil {
		p.Headers = req.Headers
	}
	switch {
	case req.APIKey == "-":
		p.APIKey = ""
	case strings.TrimSpace(req.APIKey) != "":
		p.APIKey = strings.TrimSpace(req.APIKey)
	}
	if p.BaseURL == "" {
		fail(w, "base_url is required")
		return
	}

	// Models: explicit ones win; otherwise fetch from the provider right away
	// so a fresh registration always ends with its model list in the picker.
	var models []Model
	for _, mm := range req.Models {
		mm.ID = strings.TrimSpace(mm.ID)
		if mm.ID == "" || strings.EqualFold(mm.ID, "fusion") {
			continue
		}
		mm.Detected = ""
		models = append(models, mm)
	}
	if len(models) == 0 && len(req.ModelIDs) > 0 {
		for _, mid := range cleanModelIDs(req.ModelIDs) {
			models = append(models, Model{ID: mid})
		}
	}
	// dedupe while keeping order, then cap
	seen := map[string]bool{}
	deduped := make([]Model, 0, len(models))
	for _, mm := range models {
		if seen[mm.ID] {
			continue
		}
		seen[mm.ID] = true
		deduped = append(deduped, mm)
		if len(deduped) >= maxModels {
			break
		}
	}
	models = deduped
	if len(models) == 0 {
		// nothing saved yet: a failed fetch must not half-register anything
		fetched, _, err := m.fetchUpstreamModels(p.BaseURL, p.APIKey, p.Headers)
		if err != nil {
			fail(w, "registered nothing — could not fetch models: "+err.Error())
			return
		}
		for _, f := range fetched {
			f.Detected = ""
		}
		models = fetched
	}
	p.Models = models

	m.mu.Lock()
	defer m.mu.Unlock()
	created := true
	for i, existing := range m.providers {
		if existing.ID == p.ID {
			m.providers[i] = p
			created = false
			break
		}
	}
	if created {
		m.providers = append(m.providers, p)
	}
	if err := m.saveLocked(); err != nil {
		fail(w, "could not save the provider: "+err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{
		"success": true, "created": created, "provider": p.view(),
	})
}

func (m *Manager) deleteProvider(w http.ResponseWriter, r *http.Request, id string) {
	m.mu.Lock()
	defer m.mu.Unlock()
	for i, p := range m.providers {
		if p.ID == id {
			m.providers = append(m.providers[:i], m.providers[i+1:]...)
			if err := m.saveLocked(); err != nil {
				fail(w, "removed in memory but could not save: "+err.Error())
				return
			}
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": true})
			return
		}
	}
	fail(w, "no such provider")
}

type fetchRequest struct {
	BaseURL   string `json:"base_url"`
	APIKey    string `json:"api_key"`
	ProviderID string `json:"provider_id"`
}

// resolveTarget fills base URL / key / headers from the body, falling back to
// a saved provider (by id) — a blank key never erases a saved one.
func (m *Manager) resolveTarget(req fetchRequest) (baseURL, key string, headers map[string]string, err error) {
	baseURL = strings.TrimRight(strings.TrimSpace(req.BaseURL), "/")
	key = strings.TrimSpace(req.APIKey)
	if req.ProviderID != "" {
		if p, ok := m.find(req.ProviderID); ok {
			if baseURL == "" {
				baseURL = p.BaseURL
			}
			if key == "" {
				key = p.APIKey
			}
			headers = p.Headers
		}
	}
	if baseURL == "" {
		return "", "", nil, fmt.Errorf("base_url is required")
	}
	return baseURL, key, headers, nil
}

func (m *Manager) fetchModels(w http.ResponseWriter, r *http.Request) {
	var req fetchRequest
	if err := decodeBody(r, &req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "bad request body"})
		return
	}
	baseURL, key, headers, err := m.resolveTarget(req)
	if err != nil {
		fail(w, err.Error())
		return
	}
	models, skipped, ferr := m.fetchUpstreamModels(baseURL, key, headers)
	if ferr != nil {
		fail(w, ferr.Error())
		return
	}
	if models == nil {
		models = []Model{}
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{
		"success": true, "models": models,
		"skipped_count": len(skipped), "skipped": skipped,
	})
}

type testRequest struct {
	ProviderID string   `json:"provider_id"`
	BaseURL    string   `json:"base_url"`
	APIKey     string   `json:"api_key"`
	Models     []string `json:"models"`
	ModelIDs   []string `json:"model_ids"`
}

func (m *Manager) testModels(w http.ResponseWriter, r *http.Request) {
	var req testRequest
	if err := decodeBody(r, &req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "bad request body"})
		return
	}
	ids := req.Models
	if len(ids) == 0 {
		ids = req.ModelIDs
	}
	baseURL, key, headers, err := m.resolveTarget(fetchRequest{
		BaseURL: req.BaseURL, APIKey: req.APIKey, ProviderID: req.ProviderID,
	})
	if err != nil {
		// a saved provider may still supply the models below
		if req.ProviderID == "" {
			fail(w, err.Error())
			return
		}
	}
	if len(ids) == 0 && req.ProviderID != "" {
		if p, ok := m.find(req.ProviderID); ok {
			if baseURL == "" {
				baseURL = p.BaseURL
				key = p.APIKey
				headers = p.Headers
			}
			for _, mm := range p.Models {
				ids = append(ids, mm.ID)
			}
		}
	}
	ids = cleanModelIDs(ids)
	if len(ids) == 0 {
		fail(w, "no models to test")
		return
	}
	if baseURL == "" {
		fail(w, "base_url is required")
		return
	}

	type result struct {
		Model     string `json:"model"`
		OK        bool   `json:"ok"`
		Error     string `json:"error,omitempty"`
		LatencyMs int64  `json:"latency_ms"`
	}
	results := make([]result, len(ids))
	var wg sync.WaitGroup
	sem := make(chan struct{}, 6)
	for i, id := range ids {
		wg.Add(1)
		go func(i int, id string) {
			defer wg.Done()
			sem <- struct{}{}
			defer func() { <-sem }()
			ok, errStr, latency := m.testOneModel(baseURL, key, headers, id)
			results[i] = result{Model: id, OK: ok, Error: errStr, LatencyMs: latency}
		}(i, id)
	}
	wg.Wait()
	writeJSON(w, http.StatusOK, map[string]interface{}{"success": true, "results": results})
}

func (m *Manager) doctor(w http.ResponseWriter, r *http.Request) {
	type line struct {
		Step   string `json:"step"`
		OK     bool   `json:"ok"`
		Detail string `json:"detail"`
	}
	providers := m.snapshot()
	modelCount, withKey := 0, 0
	for _, p := range providers {
		modelCount += len(p.Models)
		if p.APIKey != "" {
			withKey++
		}
	}
	lines := []line{
		{"providers registered", len(providers) > 0,
			fmt.Sprintf("%d provider(s), %d model(s)", len(providers), modelCount)},
		{"api keys stored on this device", len(providers) == 0 || withKey == len(providers),
			fmt.Sprintf("%d of %d provider(s) have a key (file 0600, never shown)", withKey, len(providers))},
		{"local gateway", true,
			"loopback OpenAI-compatible gateway at /api/byom/gateway/v1 (models + chat/completions)"},
		{"storage", true, m.filePath()},
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{
		"success": true, "lines": lines,
		"providers": len(providers), "models": modelCount,
		"gateway_path": "/api/byom/gateway/v1",
	})
}

// ---- the gateway itself ----------------------------------------------------

func (m *Manager) gatewayModels(w http.ResponseWriter, r *http.Request) {
	data := []map[string]interface{}{}
	for _, p := range m.snapshot() {
		for _, mm := range p.Models {
			data = append(data, map[string]interface{}{
				"id":       p.ID + "/" + mm.ID,
				"object":   "model",
				"owned_by": p.ID,
			})
		}
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{"object": "list", "data": data})
}

// resolveGatewayModel maps a gateway model id ("provider/model", or a bare
// model id found in exactly one provider) to its provider + upstream id.
func (m *Manager) resolveGatewayModel(id string) (storedProvider, string, bool) {
	providers := m.snapshot()
	if i := strings.Index(id, "/"); i > 0 {
		pid, mid := id[:i], id[i+1:]
		for _, p := range providers {
			if p.ID == pid {
				for _, mm := range p.Models {
					if mm.ID == mid {
						return p, mid, true
					}
				}
				// provider known but model not registered: still proxy it —
				// the user may have typed a model the fetch step skipped
				return p, mid, true
			}
		}
		return storedProvider{}, "", false
	}
	for _, p := range providers {
		for _, mm := range p.Models {
			if mm.ID == id {
				return p, id, true
			}
		}
	}
	return storedProvider{}, "", false
}

func gatewayError(w http.ResponseWriter, code int, msg string) {
	writeJSON(w, code, map[string]interface{}{
		"error": map[string]interface{}{
			"message": msg, "type": "invalid_request_error", "code": code,
		},
	})
}

func (m *Manager) gatewayChat(w http.ResponseWriter, r *http.Request) {
	body, err := io.ReadAll(io.LimitReader(r.Body, 32<<20))
	if err != nil {
		gatewayError(w, http.StatusBadRequest, "could not read the request")
		return
	}
	var raw map[string]json.RawMessage
	if json.Unmarshal(body, &raw) != nil {
		gatewayError(w, http.StatusBadRequest, "request body is not JSON")
		return
	}
	var modelID string
	if v, ok := raw["model"]; ok {
		_ = json.Unmarshal(v, &modelID)
	}
	provider, upstreamID, ok := m.resolveGatewayModel(modelID)
	if !ok {
		gatewayError(w, http.StatusNotFound,
			"model "+modelID+" is not registered — register its provider in Settings → Antigravity → Free Ai models")
		return
	}
	rawModel, _ := json.Marshal(upstreamID)
	raw["model"] = rawModel
	forward, err := json.Marshal(raw)
	if err != nil {
		gatewayError(w, http.StatusBadRequest, "could not rebuild the request")
		return
	}
	req, err := http.NewRequestWithContext(r.Context(), http.MethodPost,
		provider.BaseURL+"/chat/completions", bytes.NewReader(forward))
	if err != nil {
		gatewayError(w, http.StatusBadGateway, "could not build the upstream request")
		return
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "text/event-stream, application/json")
	for k, v := range provider.Headers {
		req.Header.Set(k, v)
	}
	if provider.APIKey != "" {
		req.Header.Set("Authorization", "Bearer "+provider.APIKey)
	}
	resp, err := m.gateway.Do(req)
	if err != nil {
		gatewayError(w, http.StatusBadGateway,
			"could not reach "+provider.BaseURL+": "+stripKey(err.Error(), provider.APIKey))
		return
	}
	defer resp.Body.Close()
	if ct := resp.Header.Get("Content-Type"); ct != "" {
		w.Header().Set("Content-Type", ct)
	}
	w.WriteHeader(resp.StatusCode)
	flusher, _ := w.(http.Flusher)
	if resp.StatusCode != http.StatusOK {
		// upstream error: pass the body through (key stripped, just in case)
		b, _ := io.ReadAll(io.LimitReader(resp.Body, 8192))
		_, _ = w.Write([]byte(stripKey(string(b), provider.APIKey)))
		return
	}
	// stream through chunk by chunk so SSE replies arrive live
	buf := make([]byte, 4096)
	for {
		n, rerr := resp.Body.Read(buf)
		if n > 0 {
			if _, werr := w.Write(buf[:n]); werr != nil {
				return
			}
			if flusher != nil {
				flusher.Flush()
			}
		}
		if rerr != nil {
			return
		}
	}
}
