# Ollama Server Implementation Notes

This router exposes an Ollama-compatible API so that any client that speaks to
Ollama (the CLI, OpenWebUI, Continue.dev in Ollama mode, etc.) can be pointed at
the cluster router instead of a real Ollama instance.

---

## Client Configuration

| Client | Setting | Value |
|---|---|---|
| Ollama CLI | `OLLAMA_HOST` | `10.0.1.251:8080` |
| OpenWebUI | Ollama Base URL | `http://10.0.1.251:8080` |

### Why the base URL has no `/ollama` suffix

The router originally mapped all Ollama endpoints under `/ollama/api/*` for OpenWebUI
compatibility (OpenWebUI concatenates its base URL with `/api/chat`, etc.).  However,
the Ollama CLI uses Go's `url.ResolveReference` to construct request URLs.  Go's
resolver treats a path component in the base URL as replaceable, so:

```
base:  http://host:8080/ollama
path:  /api/tags          ← absolute path
result: http://host:8080/api/tags   ← /ollama is GONE
```

OpenWebUI concatenates strings, so it produces `http://host:8080/ollama/api/tags`.
Because the two clients behave differently, we initially tried to support both by
mapping every endpoint at `{"/ollama/api/X", "/api/X"}`.  We later found that nothing
actually uses the `/ollama/*` paths once OpenWebUI is pointed at the bare host, so
those prefixed paths were removed.  All endpoints now live at `/api/*` only.

---

## Endpoints Implemented

| Method | Path | Purpose |
|---|---|---|
| `HEAD` | `/` | Connectivity check — the CLI sends this before any API call |
| `GET` | `/` | Returns `"Ollama is running"` (`text/plain`) |
| `POST` | `/api/chat` | Streaming chat (NDJSON) |
| `POST` | `/api/generate` | Streaming text generation (NDJSON) |
| `GET` | `/api/tags` | Model list |
| `GET` | `/api/version` | Server version |
| `GET` | `/api/ps` | Running models (always empty — router has no resident models) |
| `POST` | `/api/show` | Model metadata (returns minimal placeholder) |
| `POST` | `/api/me` | User/auth endpoint used by interactive mode (returns `{}`) |

---

## Discovery Process

These endpoints were not all known upfront.  Each was found by deploying, running the
CLI, and watching Spring's `DispatcherServlet` debug log for `404 NOT_FOUND` or
`406 NOT_ACCEPTABLE` responses.

### 1. `GET /api/version` — initial hang

The first symptom was `OLLAMA_HOST=10.0.1.251:8080 ollama list` hanging indefinitely.
The CLI calls `GET /api/version` before making any other request to verify it is
talking to an Ollama server.  Missing this endpoint caused the CLI to block waiting
for a response.

### 2. `HEAD /` — 406 NOT_ACCEPTABLE

After adding `/api/version`, the CLI still failed.  Debug logging revealed:

```
HEAD "/", parameters={}
Completed 406 NOT_ACCEPTABLE
```

The CLI sends `HEAD /` as a connectivity probe and expects any 2xx response.  Our
dashboard serves HTML at `GET /`, but the CLI's `Accept` header does not include
`text/html`, causing Spring's content-negotiation to return 406.

**Fix:** add an explicit `HEAD /` handler that bypasses content-negotiation and always
returns 200, plus a `GET /` handler that returns `"Ollama is running"` as `text/plain`.

### 3. `POST /api/ps` — missing running-model list

`ollama list` calls both `GET /api/tags` (available models) and `GET /api/ps`
(currently loaded models).  Our missing `/api/ps` returned 404, which the Ollama Go
client mapped to `"something went wrong, please see the ollama server logs for details"`.

**Fix:** return `{"models": []}` — the router has no resident models.

### 4. Empty `digest` field — CLI panic

After `/api/ps` was added, `ollama list` worked but panicked:

```
panic: runtime error: slice bounds out of range [:12] with length 0
github.com/ollama/ollama/cmd.ListHandler ... cmd.go:1029
```

The CLI truncates the `digest` field to 12 characters for display (`digest[:12]`).
Our response had `"digest": ""`, causing a slice-bounds panic on an empty string.

**Fix:** use a 64-character placeholder (`"0".repeat(64)`) — SHA256-length, all zeros.
The display shows `000000000000` in the ID column, which is cosmetically imperfect but
functional.  Real digests could be populated by proxying metadata from the actual
Ollama nodes for models that exist there.

### 5. `POST /api/show` — missing model metadata

Even with the above fixes, `ollama list` returned `"something went wrong"` in some
versions.  The CLI calls `POST /api/show` for each model to populate detail fields
before display.  404 here triggered the generic error.

**Fix:** return a minimal valid `ShowResponse` with empty strings and an empty
`families` array in `details`.

### 6. `POST /api/me` — 404 in interactive mode

Running `OLLAMA_HOST=... ollama` (without a subcommand, entering interactive mode)
called `POST /api/me` — an authentication/user endpoint used by the Ollama.com hosted
service.  404 caused interactive mode to exit.

**Fix:** return `{}`.

---

## Streaming Format

Both `/api/chat` and `/api/generate` use **NDJSON** (newline-delimited JSON), not
Server-Sent Events.  Each chunk is a complete JSON object on a single line.

### `/api/generate` chunk format
```json
{"model":"qwen2.5:7b","created_at":"2026-06-05T...","response":"Hello","done":false}
```
Final chunk:
```json
{"model":"qwen2.5:7b","created_at":"2026-06-05T...","response":"","done":true,"done_reason":"stop"}
```

### `/api/chat` chunk format
```json
{"model":"qwen2.5:7b","created_at":"2026-06-05T...","message":{"role":"assistant","content":"Hello"},"done":false}
```
Final chunk:
```json
{"model":"qwen2.5:7b","created_at":"2026-06-05T...","message":{"role":"assistant","content":""},"done":true,"done_reason":"stop"}
```

Note: `/api/chat` differs from `/api/generate` — it uses `"message": {"role","content"}`
rather than `"response"`.

### Content-type negotiation

The CLI sends `Accept: application/x-ndjson` for all chat/generate requests.  Our
`/api/chat` endpoint originally declared `produces = APPLICATION_JSON_VALUE`, causing
Spring to return **406 NOT_ACCEPTABLE** even after routing correctly.

**Fix:** remove `produces` from the mapping annotation and set the content type directly
on `HttpServletResponse` before returning the `StreamingResponseBody`.  Wrapping a
`StreamingResponseBody` inside `ResponseEntity` with a non-standard media type also
fails because Spring cannot find an `HttpMessageConverter` for
`application/x-ndjson`.  The raw `StreamingResponseBody` return (with content type set
on the response object) is handled natively by Spring's
`StreamingResponseBodyReturnValueHandler`.

---

## Async Timeout

Spring MVC's default async request timeout is 30 seconds.  MCP tool calls — especially
image generation via Flux (60–90 s) — exceed this, causing
`AsyncRequestTimeoutException` and an abrupt connection close.

**Fix:** set `spring.mvc.async.request-timeout=330000` (5.5 minutes) in
`application.properties`.  This exceeds the longest tool timeout
(`cluster.image.timeout=300s`) with a 30-second buffer.

### Keepalive pings — tried and removed

An initial attempt used empty NDJSON chunks sent every 10 seconds while a long tool
call was in progress.  This kept the TCP connection alive but had an unintended side
effect: the Ollama CLI displays an animated cursor while waiting for a response, and
receiving any chunk (even empty content) stops the animation.  Since the async timeout
setting alone is sufficient to hold the connection, the keepalive pings were removed.

---

## MCP Tool Integration

When a user prompt matches a tool predicate (`mcpTools.findMcpTool(prompt)`), the Ollama
`/api/chat` handler executes the tool inline within the `StreamingResponseBody` callback
rather than using the Anthropic `tool_use` / `tool_result` roundtrip (which requires a
three-request cycle that the Ollama CLI does not support).

```
user prompt → findMcpTool() → match
    → buildToolArguments()         (extract location, code, path, etc.)
    → mcpTools.dispatchToolCall()  (runs in CompletableFuture; main thread blocks on join())
    → extractTextFromToolResult()
    → ollamaUtils.ollamaStream()   (narrate result via qwen2.5:7b)
    → stream NDJSON chunks back to CLI
```

### Image generation narration

For image generation, the tool result contains a URL to the generated PNG.  Passing
this to qwen2.5:7b for narration causes hallucination — the model has no way to see
the image and invents a description.  The URL is instead streamed directly:

```
Image generated successfully.
View it at: http://10.0.1.251:8080/images/generated_<uuid>.png
```

For all other tools (weather, code review, etc.) the result text is passed to
qwen2.5:7b for a conversational narration before streaming.

---

## Known Limitations

| Item | Notes |
|---|---|
| `size: 0` in model list | Cluster routing aliases have no physical model file; size cannot be determined without proxying metadata from individual Ollama nodes |
| `digest: 000...` | Same reason — placeholder used to prevent CLI panic |
| `details` fields empty | `format`, `family`, `families`, etc. are blank; the real values live on individual cluster nodes |
| No multi-turn memory | Each `/api/chat` call is dispatched independently; the router's session memory is keyed by session ID from the HTTP request, which the CLI rotates per invocation |
| No native tool-calling | The Ollama protocol supports a `tools` field for structured tool use, but the router uses keyword-based detection and inline execution rather than the native protocol |
