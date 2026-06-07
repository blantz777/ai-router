# Inbound Protocol Guide

*How to connect clients and test all four wire formats the router accepts.*

The `com.lantz.protocol` package supports four inbound wire formats. Each has its own
controller, but all four funnel into the same `DispatchService.dispatch()` call and share
the same agent pool, session memory, and MCP tooling.

| Protocol | Controller | Base path | Primary clients |
|---|---|---|---|
| Anthropic | `AnthropicController` | `/v1/messages` | Claude Code |
| OpenAI | `OpenAiController` | `/v1/chat/completions` | Continue.dev, React/RN, most third-party tools |
| Ollama | `OllamaController` | `/api/chat` | OpenWebUI, Ollama CLI |
| Gemini | `GeminiController` | `/v1beta/models/{model}:generateContent` | Gemini CLI, Antigravity CLI |

Router address on the LAN: **`http://10.0.1.251:8080`**

Each controller is enabled independently via `application.properties`:

```properties
wire.enable.anthropic.controller=true
wire.enable.openai.controller=true
wire.enable.ollama.controller=true
wire.enable.gemini.controller=true
```

---

## 1. Anthropic Wire Format

**Official spec:** [Anthropic Messages API](https://docs.anthropic.com/en/api/messages)

### 1.1 Endpoint

```
POST /v1/messages
Authorization: Bearer {any-string}
Content-Type: application/json
```

### 1.2 Request shape

```json
{
  "model": "claude-sonnet-4-6",
  "max_tokens": 1024,
  "stream": false,
  "messages": [
    { "role": "user", "content": "Explain RAG in one sentence." }
  ]
}
```

Set `"stream": true` to receive a `text/event-stream` SSE response. Claude Code always
sends `stream: true`; the router handles both modes.

### 1.3 Response shape (non-streaming)

```json
{
  "id": "msg_router",
  "type": "message",
  "role": "assistant",
  "content": [{ "type": "text", "text": "RAG grounds an LLM in a knowledge base..." }],
  "model": "claude-sonnet-4-6",
  "stop_reason": "end_turn",
  "usage": { "input_tokens": 12, "output_tokens": 84 }
}
```

### 1.4 Clients

**Claude Code** (primary consumer):

```bash
export ANTHROPIC_BASE_URL=http://10.0.1.251:8080
export ANTHROPIC_API_KEY=local
export ANTHROPIC_MODEL=claude-sonnet-4-6   # any claude-* string routes to FastAgent
claude                                      # start Claude Code pointed at the router
```

**Python `anthropic` SDK:**

```python
import anthropic

client = anthropic.Anthropic(
    base_url="http://10.0.1.251:8080",
    api_key="local",
)
message = client.messages.create(
    model="claude-sonnet-4-6",
    max_tokens=256,
    messages=[{"role": "user", "content": "What is 2 + 2?"}],
)
print(message.content[0].text)
```

**curl:**

```bash
# Non-streaming
curl -s http://10.0.1.251:8080/v1/messages \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer local" \
  -d '{
    "model": "claude-sonnet-4-6",
    "max_tokens": 256,
    "stream": false,
    "messages": [{"role": "user", "content": "What is 2 + 2?"}]
  }' | jq '.content[0].text'

# Streaming (SSE)
curl -s http://10.0.1.251:8080/v1/messages \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer local" \
  -d '{
    "model": "claude-sonnet-4-6",
    "max_tokens": 256,
    "stream": true,
    "messages": [{"role": "user", "content": "What is 2 + 2?"}]
  }'
```

### 1.5 Special behaviours

- **`<system-reminder>` stripping** — Claude Code injects metadata blocks into every
  message. `AnthropicUtils.stripSystemReminders()` removes them before the prompt reaches
  any model.
- **MCP tool_use** — when the prompt matches a tool keyword, `AnthropicController` emits a
  synthetic `tool_use` SSE sequence so Claude Code calls `POST /mcp tools/call` correctly.
- **Session identity** — hashed from the API key + hour bucket; falls back to client IP
  when the key is the placeholder `"local"`.

---

## 2. OpenAI Wire Format

**Official spec:** [OpenAI Chat Completions API](https://platform.openai.com/docs/api-reference/chat)

### 2.1 Endpoints

```
POST /v1/chat/completions    ← chat inference
GET  /v1/models              ← model list (returns all routing table keys)
```

### 2.2 Request shape

```json
{
  "model": "auto",
  "stream": false,
  "messages": [
    { "role": "user", "content": "Explain RAG in one sentence." }
  ]
}
```

Use `"stream": true` for SSE. The `model` field accepts any value from the routing table;
`"auto"` is the recommended default for general chat.

### 2.3 Response shape (non-streaming)

```json
{
  "id": "chatcmpl-router",
  "object": "chat.completion",
  "model": "auto",
  "choices": [{
    "index": 0,
    "message": { "role": "assistant", "content": "RAG grounds an LLM..." },
    "finish_reason": "stop"
  }],
  "usage": { "prompt_tokens": 12, "completion_tokens": 84, "total_tokens": 96 }
}
```

### 2.4 Clients

**Continue.dev** (`~/.continue/config.json`):

```json
{
  "models": [{
    "title": "Private Cluster",
    "provider": "openai",
    "model": "auto",
    "apiBase": "http://10.0.1.251:8080/v1",
    "apiKey": "local"
  }]
}
```

**Python `openai` SDK:**

```python
from openai import OpenAI

client = OpenAI(
    base_url="http://10.0.1.251:8080/v1",
    api_key="local",
)
response = client.chat.completions.create(
    model="auto",
    messages=[{"role": "user", "content": "What is 2 + 2?"}],
)
print(response.choices[0].message.content)
```

**React / React Native** (`openai` npm package):

```js
import OpenAI from 'openai';

const client = new OpenAI({
  baseURL: 'http://10.0.1.251:8080/v1',
  apiKey: 'local',
  dangerouslyAllowBrowser: true,
});

const response = await client.chat.completions.create({
  model: 'auto',
  messages: [{ role: 'user', content: 'What is 2 + 2?' }],
}, { headers: { 'X-Session-Id': 'my-session-123' } });  // header preserves memory across requests

console.log(response.choices[0].message.content);
```

**curl:**

```bash
# Non-streaming
curl -s http://10.0.1.251:8080/v1/chat/completions \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer local" \
  -d '{
    "model": "auto",
    "stream": false,
    "messages": [{"role": "user", "content": "What is 2 + 2?"}]
  }' | jq '.choices[0].message.content'

# Streaming (SSE)
curl -s http://10.0.1.251:8080/v1/chat/completions \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer local" \
  -d '{
    "model": "auto",
    "stream": true,
    "messages": [{"role": "user", "content": "What is 2 + 2?"}]
  }'

# Specialist routing — send directly to CoderAgent
curl -s http://10.0.1.251:8080/v1/chat/completions \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer local" \
  -d '{
    "model": "coder",
    "stream": false,
    "messages": [{"role": "user", "content": "Write a Java bubble sort."}]
  }' | jq '.choices[0].message.content'

# List available models
curl -s http://10.0.1.251:8080/v1/models | jq '.data[].id'
```

### 2.5 Special behaviours

- **Session identity** — reads `id` from the request body (OpenWebUI); `X-Session-Id`
  header (React); falls back to `null` for Continue.dev, which sends full history inline.
- **Streaming on specialist paths** — Planner, Coder, and Critics run synchronously; the
  result is wrapped as a single SSE payload with correct stop events.

---

## 3. Ollama Wire Format

**Official spec:** [Ollama REST API](https://github.com/ollama/ollama/blob/main/docs/api.md)

### 3.1 Endpoints

```
HEAD /              ← connectivity check (Ollama CLI verifies server before any call)
GET  /              ← returns "Ollama is running" (text/plain)
POST /api/chat      ← chat inference (NDJSON streaming)
POST /api/generate  ← raw generation (NDJSON streaming)
GET  /api/tags      ← model list
GET  /api/version   ← server version
GET  /api/ps        ← running models (returns empty list)
POST /api/show      ← model metadata
POST /api/me        ← auth stub (returns empty object)
```

### 3.2 Request shape

```json
{
  "model": "auto",
  "stream": false,
  "messages": [
    { "role": "user", "content": "Explain RAG in one sentence." }
  ]
}
```

### 3.3 Response shape (non-streaming)

```json
{
  "model": "auto",
  "message": { "role": "assistant", "content": "RAG grounds an LLM..." },
  "done": true
}
```

Streaming responses are newline-delimited JSON objects (NDJSON), each with `"done": false`
until the final chunk where `"done": true`.

### 3.4 Clients

**Ollama CLI** — the Go URL resolver strips path prefixes, so point at the bare host:

```bash
export OLLAMA_HOST=10.0.1.251:8080

ollama list                         # calls GET /api/tags
ollama run auto                     # general chat via FastAgent
ollama run coder                    # routes to CoderAgent
ollama run planner                  # routes to PlannerAgent
ollama run rag                      # routes to RagAgent + Qdrant
echo "Write a Java sort" | ollama run coder   # single-shot pipe
```

**OpenWebUI** (Admin Panel → Settings → Connections):

```
Ollama Base URL: http://10.0.1.251:8080
```

Set the default model to `auto` in the model selector. All other models in the routing
table are automatically visible via `/api/tags`.

**Python `ollama` SDK:**

```python
import ollama

client = ollama.Client(host='http://10.0.1.251:8080')
response = client.chat(
    model='auto',
    messages=[{'role': 'user', 'content': 'What is 2 + 2?'}],
)
print(response['message']['content'])
```

**curl:**

```bash
# Non-streaming
curl -s http://10.0.1.251:8080/api/chat \
  -H "Content-Type: application/json" \
  -d '{
    "model": "auto",
    "stream": false,
    "messages": [{"role": "user", "content": "What is 2 + 2?"}]
  }' | jq '.message.content'

# Streaming (NDJSON)
curl -s http://10.0.1.251:8080/api/chat \
  -H "Content-Type: application/json" \
  -d '{
    "model": "auto",
    "stream": true,
    "messages": [{"role": "user", "content": "What is 2 + 2?"}]
  }'

# Model list
curl -s http://10.0.1.251:8080/api/tags | jq '.models[].name'

# Version check
curl -s http://10.0.1.251:8080/api/version | jq .
```

### 3.5 Special behaviours

- **MCP tool detection** — `OllamaService` checks the prompt against
  `ClusterMcpTools.findMcpTool()` and dispatches tool calls without Anthropic-style
  `tool_use` blocks.
- **FastAgent streaming** — uses real-time Ollama token proxying; tokens appear as they are
  generated.
- **Session identity** — reads `X-Session-Id` header if present; otherwise `null`.

---

## 4. Gemini Wire Format

**Official spec:** [Gemini API — generateContent](https://ai.google.dev/api/generate-content)

### 4.1 Endpoints

```
POST /v1beta/models/{model}:generateContent        ← synchronous
POST /v1beta/models/{model}:streamGenerateContent  ← streaming (Phase 1: single buffered response)
```

The model name is in the URL path, not the request body.

### 4.2 Request shape

```json
{
  "contents": [
    { "role": "user",  "parts": [{ "text": "Explain RAG in one sentence." }] },
    { "role": "model", "parts": [{ "text": "RAG grounds an LLM in a knowledge base..." }] },
    { "role": "user",  "parts": [{ "text": "Now explain it to a 10-year-old." }] }
  ],
  "generationConfig": {
    "temperature": 0.7,
    "maxOutputTokens": 1024
  }
}
```

Key differences from OpenAI/Anthropic:

- Model name is in the URL path, not the body
- Messages are under `contents[].parts[].text`, not `messages[].content`
- Assistant role is `"model"`, not `"assistant"`
- Config block is `generationConfig`, not top-level `temperature`/`max_tokens`

### 4.3 Response shape

```json
{
  "candidates": [{
    "content": {
      "role": "model",
      "parts": [{ "text": "Here is the answer..." }]
    },
    "finishReason": "STOP"
  }]
}
```

### 4.4 Clients

**Gemini CLI:**

```bash
npm install -g @google/gemini-cli     # install once

export GOOGLE_GEMINI_BASE_URL=http://10.0.1.251:8080
export GEMINI_API_KEY=local           # router ignores key validation on the LAN
gemini                                # interactive REPL — defaults to gemini-2.0-flash → FastAgent
gemini -m coder                       # route to CoderAgent
gemini -m planner                     # route to PlannerAgent
echo "What is 2+2?" | gemini         # single-shot pipe
```

**Antigravity CLI** (Gemini CLI successor for free-tier Google accounts; same wire format):

```bash
export GOOGLE_GEMINI_BASE_URL=http://10.0.1.251:8080
export GEMINI_API_KEY=local
antigravity                           # GeminiController handles it identically
```

**Python `google-generativeai` SDK:**

```python
import google.generativeai as genai

genai.configure(
    api_key="local",
    client_options={"api_endpoint": "http://10.0.1.251:8080"},
)
model = genai.GenerativeModel("gemini-2.0-flash")
response = model.generate_content("What is 2 + 2?")
print(response.text)
```

**curl:**

```bash
# Synchronous — gemini-2.0-flash routes to FastAgent
curl -s http://10.0.1.251:8080/v1beta/models/gemini-2.0-flash:generateContent \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer local" \
  -d '{
    "contents": [{"role": "user", "parts": [{"text": "What is 2 + 2?"}]}]
  }' | jq '.candidates[0].content.parts[0].text'

# Route to a specialist agent by model name
curl -s http://10.0.1.251:8080/v1beta/models/coder:generateContent \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer local" \
  -d '{
    "contents": [{"role": "user", "parts": [{"text": "Write a Java bubble sort."}]}]
  }' | jq '.candidates[0].content.parts[0].text'

# Streaming endpoint (returns single buffered JSON in Phase 1)
curl -s "http://10.0.1.251:8080/v1beta/models/gemini-2.0-flash:streamGenerateContent" \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer local" \
  -d '{
    "contents": [{"role": "user", "parts": [{"text": "What is 2 + 2?"}]}]
  }' | jq '.candidates[0].content.parts[0].text'

# Multi-turn conversation
curl -s http://10.0.1.251:8080/v1beta/models/gemini-2.0-flash:generateContent \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer local" \
  -d '{
    "contents": [
      {"role": "user",  "parts": [{"text": "My name is Brian."}]},
      {"role": "model", "parts": [{"text": "Hello Brian, how can I help?"}]},
      {"role": "user",  "parts": [{"text": "What is my name?"}]}
    ]
  }' | jq '.candidates[0].content.parts[0].text'
```

### 4.5 Special behaviours

- **Session identity** — `SessionIdExtractor.extractGemini()` checks for an `X-Session-Id`
  header; falls back to `"gemini:<client-IP>"`. Gemini CLI does not send a session token.
- **Multi-turn history** — the full conversation is passed in `contents[]` by the client.
  `GeminiAdapter.toPrompt()` flattens all parts into a single prompt string.
- **`streamGenerateContent` (Phase 1)** — returns a single complete JSON object. Gemini
  clients handle this correctly; progressive streaming is deferred until `DispatchService`
  streaming is available.

---

## 5. Routing Table

All four protocols share the same routing logic. The model name (from the body, or from the
URL path for Gemini) selects the agent:

| Model name | Agent | Node |
|---|---|---|
| `auto`, `fast`, `qwen2.5:7b`, `llama3.2:8b`, any `claude-*` | FastAgent | M4 Mini — qwen2.5:7b |
| `planner`, `llama3:70b` | PlannerAgent | Mac Pro — llama3:70b |
| `coder`, `qwen2.5-coder:32b` | CoderAgent | 2018 Mac Mini — qwen2.5-coder:32b |
| `review`, `critic`, `mistral:7b`, `deepseek-coder:6.7b` | Critics (parallel) | Intel Minis |
| `rag`, `documents` | RagAgent | M4 Mini — qwen2.5:7b + Qdrant |
| `gemini-2.0-flash`, `gemini-2.5-pro` (unrecognised names) | FastAgent (default) | M4 Mini |

Any model name not matched by the specialist table falls through to `FastAgent`.

---

## 6. Session Memory

All four protocols share the same `SessionMemoryStore` (30-minute idle eviction).

| Protocol | Session ID source |
|---|---|
| Anthropic | SHA-256 hash of API key + hour bucket; IP fallback when key is `"local"` |
| OpenAI | `id` field in request body (OpenWebUI); `X-Session-Id` header (React); `null` for Continue.dev |
| Ollama | `X-Session-Id` header if present; otherwise `null` |
| Gemini | `X-Session-Id` header if present; otherwise `"gemini:<client-IP>"` |

To force a specific session ID from any client, add:

```
X-Session-Id: my-custom-session-id
```

---

## 7. Smoke-test All Four Protocols

Run these four requests in sequence to confirm all controllers are alive after a deployment:

```bash
ROUTER=http://10.0.1.251:8080
Q='What is 2 + 2? Reply with only the number.'

echo "--- Anthropic ---"
curl -s $ROUTER/v1/messages \
  -H "Content-Type: application/json" -H "Authorization: Bearer local" \
  -d "{\"model\":\"claude-sonnet-4-6\",\"max_tokens\":16,\"stream\":false,\"messages\":[{\"role\":\"user\",\"content\":\"$Q\"}]}" \
  | jq -r '.content[0].text'

echo "--- OpenAI ---"
curl -s $ROUTER/v1/chat/completions \
  -H "Content-Type: application/json" -H "Authorization: Bearer local" \
  -d "{\"model\":\"auto\",\"stream\":false,\"messages\":[{\"role\":\"user\",\"content\":\"$Q\"}]}" \
  | jq -r '.choices[0].message.content'

echo "--- Ollama ---"
curl -s $ROUTER/api/chat \
  -H "Content-Type: application/json" \
  -d "{\"model\":\"auto\",\"stream\":false,\"messages\":[{\"role\":\"user\",\"content\":\"$Q\"}]}" \
  | jq -r '.message.content'

echo "--- Gemini ---"
curl -s "$ROUTER/v1beta/models/gemini-2.0-flash:generateContent" \
  -H "Content-Type: application/json" -H "Authorization: Bearer local" \
  -d "{\"contents\":[{\"role\":\"user\",\"parts\":[{\"text\":\"$Q\"}]}]}" \
  | jq -r '.candidates[0].content.parts[0].text'
```

All four should return `4`. Check the router log if any request fails:

```bash
ssh brian@10.0.1.251 'tail -50 ~/nohup.out'
```
