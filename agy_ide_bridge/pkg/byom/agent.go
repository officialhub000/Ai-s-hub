package byom

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"time"
)

// The agent loop behind POST /api/byom/agent: the app sends the conversation
// (OpenAI-shaped messages) and the chat workspace, and this handler runs the
// tool-calling loop against the provider — streaming the model's text and
// reasoning live, executing each tool call on this device (shell + files,
// jailed to the bridge home and the workspace), feeding the results back, and
// streaming step events the app renders as tool cards in the chat:
//
//	{"type":"text","delta":"..."}                    model text, live
//	{"type":"reasoning","delta":"..."}               reasoning text, live
//	{"type":"tool_call","id":"...","name":"bash","args":{...}}
//	{"type":"tool_result","id":"...","name":"bash","ok":true,"output":"...","ms":42,"exit_code":0}
//	{"type":"error","message":"..."} / {"type":"done"}
//
// A provider that rejects the tools parameter is retried as a plain chat
// model for that run, so registering a chat-only model still works: it just
// answers without tool steps.

const maxAgentSteps = 30

// maxToolOutput caps one tool result handed back to the model (and shown in
// the chat), so a noisy command cannot flood the conversation.
const maxToolOutput = 32 * 1024

const bashTimeout = 120 * time.Second

const byomAgentSystemPrompt = "You are an autonomous coding agent in Ai'sHub running on the user's device. " +
	"Use the tools to inspect the workspace, read and edit files, and run commands. " +
	"Paths may be absolute or relative to the workspace. " +
	"Prefer small, verifiable steps: look first, change, then run or build to check the result. " +
	"When the task is done, reply with a concise summary of what you did and anything left."

func byomToolDefs() []map[string]interface{} {
	str := func(desc string) map[string]interface{} {
		return map[string]interface{}{"type": "string", "description": desc}
	}
	fn := func(name, desc string, props map[string]interface{}, required ...string) map[string]interface{} {
		params := map[string]interface{}{"type": "object", "properties": props}
		if len(required) > 0 {
			params["required"] = required
		}
		return map[string]interface{}{
			"type": "function",
			"function": map[string]interface{}{
				"name":        name,
				"description": desc,
				"parameters":  params,
			},
		}
	}
	return []map[string]interface{}{
		fn("bash", "Run a shell command and return its combined output. Runs on this device in the chat workspace (or cwd) in a Linux environment; use it to build, test, inspect and run code.", map[string]interface{}{
			"command": str("The shell command to run."),
			"cwd":     str("Working directory for the command (default: the chat workspace)."),
		}, "command"),
		fn("read_file", "Read a text file. Relative paths resolve against the workspace.", map[string]interface{}{
			"path": str("File path to read."),
		}, "path"),
		fn("write_file", "Create or overwrite a text file with the given content (parent folders are created).", map[string]interface{}{
			"path":    str("File path to write."),
			"content": str("The full file content."),
		}, "path", "content"),
		fn("list_dir", "List a directory's entries (folders end with /).", map[string]interface{}{
			"path": str("Directory to list (default: the workspace)."),
		}),
		fn("search_files", "Search file contents under a folder with a regular expression (like grep -rn).", map[string]interface{}{
			"pattern": str("Regular expression to search for."),
			"path":    str("Folder to search from (default: the workspace)."),
		}, "pattern"),
	}
}

type agentRequest struct {
	Model     string                   `json:"model"`
	Workspace string                   `json:"workspace"`
	Messages  []map[string]interface{} `json:"messages"`
}

type toolCallAcc struct {
	ID   string
	Name string
	Args string
}

type roundTripResult struct {
	content string
	calls   []toolCallAcc
}

func (m *Manager) runAgent(w http.ResponseWriter, r *http.Request) {
	var req agentRequest
	if err := json.NewDecoder(io.LimitReader(r.Body, 32<<20)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]interface{}{"success": false, "error": "bad request body"})
		return
	}
	provider, upstreamID, ok := m.resolveGatewayModel(req.Model)
	if !ok {
		writeJSON(w, http.StatusNotFound, map[string]interface{}{
			"error": map[string]interface{}{
				"message": "model " + req.Model + " is not registered — register its provider in Settings → Antigravity → Free Ai models",
				"type":    "invalid_request_error", "code": 404,
			},
		})
		return
	}
	flusher, _ := w.(http.Flusher)
	w.Header().Set("Content-Type", "text/event-stream")
	w.Header().Set("Cache-Control", "no-cache")
	w.WriteHeader(http.StatusOK)
	emit := func(v map[string]interface{}) {
		b, _ := json.Marshal(v)
		fmt.Fprintf(w, "data: %s\n\n", b)
		if flusher != nil {
			flusher.Flush()
		}
	}

	workspace := strings.TrimSpace(strings.TrimPrefix(req.Workspace, "file://"))
	if workspace != "" {
		if abs, err := filepath.Abs(workspace); err == nil {
			workspace = abs
		}
	}
	roots := m.toolRoots(workspace)

	messages := make([]map[string]interface{}, 0, len(req.Messages)+1)
	messages = append(messages, map[string]interface{}{"role": "system", "content": byomAgentSystemPrompt})
	messages = append(messages, req.Messages...)

	withTools := true
	for step := 0; step < maxAgentSteps; step++ {
		if r.Context().Err() != nil {
			return
		}
		res, status400, err := m.chatRoundTrip(r.Context(), provider, upstreamID, messages, withTools, emit)
		if err != nil {
			emit(map[string]interface{}{"type": "error", "message": stripKey(err.Error(), provider.APIKey)})
			emit(map[string]interface{}{"type": "done"})
			return
		}
		if status400 && withTools {
			// the provider refuses the tools parameter: continue as a plain chat model
			withTools = false
			step--
			continue
		}
		if len(res.calls) == 0 {
			emit(map[string]interface{}{"type": "done"})
			return
		}

		toolCallsJSON := make([]map[string]interface{}, 0, len(res.calls))
		for _, call := range res.calls {
			toolCallsJSON = append(toolCallsJSON, map[string]interface{}{
				"id":   call.ID,
				"type": "function",
				"function": map[string]interface{}{
					"name":      call.Name,
					"arguments": call.Args,
				},
			})
		}
		messages = append(messages, map[string]interface{}{
			"role": "assistant", "content": res.content, "tool_calls": toolCallsJSON,
		})
		for _, call := range res.calls {
			args := map[string]interface{}{}
			_ = json.Unmarshal([]byte(call.Args), &args)
			emit(map[string]interface{}{"type": "tool_call", "id": call.ID, "name": call.Name, "args": args})
			out := m.runTool(r.Context(), call.Name, args, roots, workspace)
			ev := map[string]interface{}{
				"type": "tool_result", "id": call.ID, "name": call.Name,
				"ok": out.OK, "output": out.Output, "ms": out.Ms,
			}
			if out.ExitCode != nil {
				ev["exit_code"] = *out.ExitCode
			}
			emit(ev)
			messages = append(messages, map[string]interface{}{
				"role": "tool", "tool_call_id": call.ID, "content": out.Output,
			})
		}
	}
	emit(map[string]interface{}{
		"type": "error",
		"message": fmt.Sprintf("Agent step limit reached (%d tool rounds). Ask the model to continue if needed.", maxAgentSteps),
	})
	emit(map[string]interface{}{"type": "done"})
}

// chatRoundTrip sends one streaming chat completion and reassembles text,
// reasoning and tool calls. Text and reasoning deltas are emitted live via
// emit. A 400 answer to a tools request comes back as status400 so the caller
// can retry without tools.
func (m *Manager) chatRoundTrip(ctx context.Context, p storedProvider, modelID string, messages []map[string]interface{}, withTools bool, emit func(map[string]interface{})) (roundTripResult, bool, error) {
	payload := map[string]interface{}{
		"model":    modelID,
		"messages": messages,
		"stream":   true,
	}
	if withTools {
		payload["tools"] = byomToolDefs()
	}
	raw, err := json.Marshal(payload)
	if err != nil {
		return roundTripResult{}, false, err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, p.BaseURL+"/chat/completions", bytes.NewReader(raw))
	if err != nil {
		return roundTripResult{}, false, err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "text/event-stream")
	for k, v := range p.Headers {
		req.Header.Set(k, v)
	}
	if p.APIKey != "" {
		req.Header.Set("Authorization", "Bearer "+p.APIKey)
	}
	resp, err := m.gateway.Do(req)
	if err != nil {
		return roundTripResult{}, false, fmt.Errorf("could not reach %s: %v", p.BaseURL, stripKey(err.Error(), p.APIKey))
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		b, _ := io.ReadAll(io.LimitReader(resp.Body, 8192))
		if resp.StatusCode == http.StatusBadRequest && withTools {
			return roundTripResult{}, true, nil
		}
		return roundTripResult{}, false, fmt.Errorf("%s answered HTTP %d: %s", p.BaseURL, resp.StatusCode, snippet(b, p.APIKey, 300))
	}

	var result roundTripResult
	var accs []*toolCallAcc
	var contentType = resp.Header.Get("Content-Type")
	if !strings.Contains(contentType, "text/event-stream") {
		// a provider that ignores stream=true: one JSON body to fall back on
		body, rerr := io.ReadAll(io.LimitReader(resp.Body, 8<<20))
		if rerr != nil {
			return result, false, rerr
		}
		var parsed struct {
			Choices []struct {
				Message struct {
					Content   string `json:"content"`
					Reasoning string `json:"reasoning_content"`
					ToolCalls []struct {
						ID       string `json:"id"`
						Function struct {
							Name      string `json:"name"`
							Arguments string `json:"arguments"`
						} `json:"function"`
					} `json:"tool_calls"`
				} `json:"message"`
			} `json:"choices"`
		}
		if json.Unmarshal(body, &parsed) == nil && len(parsed.Choices) > 0 {
			msg := parsed.Choices[0].Message
			if msg.Reasoning != "" {
				emit(map[string]interface{}{"type": "reasoning", "delta": msg.Reasoning})
			}
			if msg.Content != "" {
				result.content += msg.Content
				emit(map[string]interface{}{"type": "text", "delta": msg.Content})
			}
			for _, tc := range msg.ToolCalls {
				result.calls = append(result.calls, toolCallAcc{ID: tc.ID, Name: tc.Function.Name, Args: tc.Function.Arguments})
			}
		}
		return result, false, nil
	}

	scanner := bufio.NewScanner(resp.Body)
	scanner.Buffer(make([]byte, 0, 64*1024), 10<<20)
	for scanner.Scan() {
		line := scanner.Text()
		if !strings.HasPrefix(line, "data:") {
			continue
		}
		data := strings.TrimSpace(line[len("data:"):])
		if data == "[DONE]" {
			break
		}
		var chunk struct {
			Choices []struct {
				Delta struct {
					Content        string `json:"content"`
					Reasoning      string `json:"reasoning_content"`
					ReasoningAlt   string `json:"reasoning"`
					ToolCalls      []struct {
						Index    int    `json:"index"`
						ID       string `json:"id"`
						Function struct {
							Name      string `json:"name"`
							Arguments string `json:"arguments"`
						} `json:"function"`
					} `json:"tool_calls"`
				} `json:"delta"`
			} `json:"choices"`
		}
		if json.Unmarshal([]byte(data), &chunk) != nil || len(chunk.Choices) == 0 {
			continue
		}
		delta := chunk.Choices[0].Delta
		if delta.Content != "" {
			result.content += delta.Content
			emit(map[string]interface{}{"type": "text", "delta": delta.Content})
		}
		reasoning := delta.Reasoning
		if reasoning == "" {
			reasoning = delta.ReasoningAlt
		}
		if reasoning != "" {
			emit(map[string]interface{}{"type": "reasoning", "delta": reasoning})
		}
		for _, tc := range delta.ToolCalls {
			for len(accs) <= tc.Index {
				accs = append(accs, &toolCallAcc{})
			}
			acc := accs[tc.Index]
			if tc.ID != "" {
				acc.ID = tc.ID
			}
			if tc.Function.Name != "" {
				acc.Name = tc.Function.Name
			}
			acc.Args += tc.Function.Arguments
		}
	}
	if err := scanner.Err(); err != nil && ctx.Err() == nil {
		return result, false, fmt.Errorf("reading the reply failed: %v", stripKey(err.Error(), p.APIKey))
	}
	for _, acc := range accs {
		if acc.ID != "" || acc.Name != "" {
			result.calls = append(result.calls, *acc)
		}
	}
	return result, false, nil
}

// ---- tools -----------------------------------------------------------------

type toolResult struct {
	OK       bool
	Output   string
	ExitCode *int
	Ms       int64
}

func capOutput(s string) string {
	if len(s) > maxToolOutput {
		return s[:maxToolOutput] + "\n…(truncated)"
	}
	return s
}

func argStr(args map[string]interface{}, key string) string {
	if v, ok := args[key].(string); ok {
		return v
	}
	return ""
}

func failResult(msg string) toolResult {
	return toolResult{OK: false, Output: msg}
}

// toolRoots are the directories tools may touch: the bridge home, the
// configured workspace and this chat's workspace.
func (m *Manager) toolRoots(workspace string) []string {
	seen := map[string]bool{}
	var roots []string
	for _, r := range []string{m.home, m.workspace, workspace} {
		r = strings.TrimSpace(r)
		if r == "" {
			continue
		}
		if abs, err := filepath.Abs(r); err == nil {
			r = abs
		}
		if !seen[r] {
			seen[r] = true
			roots = append(roots, r)
		}
	}
	return roots
}

func withinRoots(p string, roots []string) bool {
	for _, root := range roots {
		if p == root || strings.HasPrefix(p, root+string(filepath.Separator)) {
			return true
		}
	}
	return false
}

// resolveToolPath turns a model-supplied path into an absolute one inside the
// allowed roots (relative paths resolve against the workspace).
func (m *Manager) resolveToolPath(p, def string, roots []string) (string, error) {
	p = strings.TrimSpace(p)
	if p == "" {
		p = def
	}
	if p == "" {
		p = m.home
	}
	if !filepath.IsAbs(p) {
		base := def
		if base == "" {
			base = m.home
		}
		p = filepath.Join(base, p)
	}
	p = filepath.Clean(p)
	if abs, err := filepath.Abs(p); err == nil {
		p = abs
	}
	if !withinRoots(p, roots) {
		return "", fmt.Errorf("path is outside the workspace: %s", p)
	}
	return p, nil
}

type limitedWriter struct {
	w         io.Writer
	left      int
	truncated bool
}

func (l *limitedWriter) Write(p []byte) (int, error) {
	origLen := len(p)
	if l.left <= 0 {
		l.truncated = true
		return origLen, nil
	}
	if len(p) > l.left {
		p = p[:l.left]
		l.truncated = true
	}
	n, err := l.w.Write(p)
	l.left -= n
	if l.left < 0 {
		l.left = 0
	}
	return origLen, err
}

func (m *Manager) runTool(ctx context.Context, name string, args map[string]interface{}, roots []string, workspace string) (res toolResult) {
	start := time.Now()
	defer func() { res.Ms = time.Since(start).Milliseconds() }()

	switch name {
	case "bash":
		command := argStr(args, "command")
		if strings.TrimSpace(command) == "" {
			return failResult("bash needs a command")
		}
		cwd, err := m.resolveToolPath(argStr(args, "cwd"), workspace, roots)
		if err != nil {
			return failResult(err.Error())
		}
		if fi, serr := os.Stat(cwd); serr != nil || !fi.IsDir() {
			cwd = workspace
			if cwd == "" {
				cwd = m.home
			}
		}
		shell, serr := exec.LookPath("bash")
		if serr != nil {
			shell = "/system/bin/sh"
		}
		ctx2, cancel := context.WithTimeout(ctx, bashTimeout)
		defer cancel()
		cmd := exec.CommandContext(ctx2, shell, "-c", command)
		cmd.Dir = cwd
		cmd.Env = os.Environ()
		var buf bytes.Buffer
		lw := &limitedWriter{w: &buf, left: maxToolOutput}
		cmd.Stdout = lw
		cmd.Stderr = lw
		code := 0
		exitCode := &code
		ok := true
		if runErr := cmd.Run(); runErr != nil {
			ok = false
			if ee, isExit := runErr.(*exec.ExitError); isExit {
				code = ee.ExitCode()
				buf.WriteString(fmt.Sprintf("\n[exit code %d]", code))
			} else {
				buf.WriteString("\n" + runErr.Error())
			}
		}
		out := buf.String()
		if lw.truncated {
			out += "\n…(output truncated)"
		}
		return toolResult{OK: ok, Output: capOutput(out), ExitCode: exitCode}

	case "read_file":
		path, err := m.resolveToolPath(argStr(args, "path"), workspace, roots)
		if err != nil {
			return failResult(err.Error())
		}
		f, err := os.Open(path)
		if err != nil {
			return failResult(err.Error())
		}
		defer f.Close()
		data, err := io.ReadAll(io.LimitReader(f, 256<<1024))
		if err != nil {
			return failResult(err.Error())
		}
		out := string(data)
		if fi, serr := f.Stat(); serr == nil && fi.Size() > int64(len(data)) {
			out += "\n…(file truncated at 256 KB)"
		}
		return toolResult{OK: true, Output: capOutput(out)}

	case "write_file":
		path, err := m.resolveToolPath(argStr(args, "path"), workspace, roots)
		if err != nil {
			return failResult(err.Error())
		}
		content := argStr(args, "content")
		if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
			return failResult(err.Error())
		}
		if err := os.WriteFile(path, []byte(content), 0o644); err != nil {
			return failResult(err.Error())
		}
		return toolResult{OK: true, Output: fmt.Sprintf("wrote %s (%d bytes)", path, len(content))}

	case "list_dir":
		path, err := m.resolveToolPath(argStr(args, "path"), workspace, roots)
		if err != nil {
			return failResult(err.Error())
		}
		entries, err := os.ReadDir(path)
		if err != nil {
			return failResult(err.Error())
		}
		names := make([]string, 0, len(entries))
		byName := map[string]os.DirEntry{}
		for _, e := range entries {
			names = append(names, e.Name())
			byName[e.Name()] = e
		}
		sort.Strings(names)
		var lines []string
		for _, n := range names {
			e := byName[n]
			if e.IsDir() {
				lines = append(lines, n+"/")
			} else if fi, ferr := e.Info(); ferr == nil {
				lines = append(lines, fmt.Sprintf("%s\t%d", n, fi.Size()))
			} else {
				lines = append(lines, n)
			}
		}
		out := strings.Join(lines, "\n")
		if out == "" {
			out = "(empty directory)"
		}
		return toolResult{OK: true, Output: capOutput(out)}

	case "search_files":
		pattern := argStr(args, "pattern")
		if pattern == "" {
			return failResult("search_files needs a pattern")
		}
		re, err := regexp.Compile(pattern)
		if err != nil {
			return failResult("invalid regular expression: " + err.Error())
		}
		root, err := m.resolveToolPath(argStr(args, "path"), workspace, roots)
		if err != nil {
			return failResult(err.Error())
		}
		skipDirs := map[string]bool{
			".git": true, "node_modules": true, ".cache": true,
			"build": true, ".gradle": true, ".cxx": true, "__pycache__": true,
		}
		var matches []string
		stop := fmt.Errorf("enough matches")
		_ = filepath.WalkDir(root, func(p string, d os.DirEntry, err error) error {
			if err != nil {
				return nil
			}
			if d.IsDir() {
				if skipDirs[d.Name()] {
					return filepath.SkipDir
				}
				return nil
			}
			if fi, ferr := d.Info(); ferr != nil || fi.Size() > 1<<20 {
				return nil
			}
			f, ferr := os.Open(p)
			if ferr != nil {
				return nil
			}
			scanner := bufio.NewScanner(f)
			scanner.Buffer(make([]byte, 0, 64*1024), 1<<20)
			lineNo := 0
			for scanner.Scan() {
				lineNo++
				text := scanner.Text()
				if re.MatchString(text) {
					shown := strings.TrimSpace(text)
					if len(shown) > 240 {
						shown = shown[:240] + "…"
					}
					matches = append(matches, fmt.Sprintf("%s:%d: %s", p, lineNo, shown))
					if len(matches) >= 100 {
						f.Close()
						return stop
					}
				}
			}
			f.Close()
			return nil
		})
		out := strings.Join(matches, "\n")
		if out == "" {
			out = "(no matches)"
		}
		return toolResult{OK: true, Output: capOutput(out)}
	}
	return failResult("unknown tool: " + name)
}
