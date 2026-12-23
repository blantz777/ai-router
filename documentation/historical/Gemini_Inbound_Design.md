# Gemini Inbound Interface Design

> **Status: IMPLEMENTED (Approach B).** The native `GeminiController` described here was built and
> the Gemini CLI integration works end-to-end. The wire-format and DTO descriptions below remain
> accurate, but note the following corrections to the "where it lives" details:
> - The Gemini classes now live in the **`net.blantz:frontend-protocols`** library, package
>   **`net.blantz.protocol.gemini`** (`GeminiController`, `GeminiService`, `GeminiAdapter`,
>   `GeminiRequest`, `GeminiResponse`) — **not** `net.blantz.airouter.gemini` /
>   `net.blantz.airouter.controller` as the code samples show. The controller is gated by
>   `wire.enable.gemini.controller`.
> - Session-ID handling lives in `net.blantz.protocol.utils.SessionIdExtractor`; Gemini scorer
>   (complexity-rubric) sessions use a `{id}:scorer` suffix so MCP tool detection is skipped for them.
> - **Approach A (the OpenAI-shim / `ProviderRegistry` route in §3.1) was never built** — the
>   `Wildcard_Provider_Proxy_Design.md` it references is itself superseded. Ignore the
>   `provider.gemini.*` property snippet; outbound Gemini, if needed, is a `backends[*]` entry of
>   `type=gemini` (see `Backend_Registry_Design.md`).
>
> The remaining sections are retained as design background; treat package/class paths as indicative,
> not literal.

*Adds a native `GeminiController` so clients that speak Google's Gemini wire format
can talk to the router — and documents how Gemini CLI and Google ADK CLI connect to it.*

---

## 1. Problem Statement

Google's Gemini API uses a different JSON schema and URL structure from OpenAI.
A client configured for Gemini (like the Gemini CLI or the Google ADK SDK) cannot
talk to the existing `OpenAiController` without a compatibility shim.

There are two approaches, in order of implementation effort:

| Approach | Effort | What it enables |
|---|---|---|
| **A. OpenAI shim** (no new code) | Zero | Any client that can point to Google's own OpenAI-compatible relay, or the router's existing `/v1/chat/completions`, can work today |
| **B. Native GeminiController** | Medium | Clients that speak the real Gemini wire format connect directly to the router without reconfiguration |

Both are documented below. Start with A to unblock testing; implement B when you want
Gemini CLI or ADK to connect to the router's local agents instead of hitting Google directly.

---

## 2. Gemini Wire Format

### 2.1 Request

Native Gemini uses a different endpoint and JSON structure:

```
POST /v1beta/models/{model}:generateContent
POST /v1beta/models/{model}:streamGenerateContent   ← streaming
Authorization: Bearer {GEMINI_API_KEY}
Content-Type: application/json
```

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

Key differences from OpenAI:

- URL carries the model name: `/v1beta/models/gemini-2.0-flash:generateContent`
- Messages live under `contents[].parts[].text`, not `messages[].content`
- Assistant role is `"model"`, not `"assistant"`
- Config block is `generationConfig`, not top-level `temperature`/`max_tokens`

### 2.2 Response

```json
{
  "candidates": [{
    "content": {
      "role": "model",
      "parts": [{ "text": "Here is the answer..." }]
    },
    "finishReason": "STOP"
  }],
  "usageMetadata": {
    "promptTokenCount": 12,
    "candidatesTokenCount": 84,
    "totalTokenCount": 96
  }
}
```

### 2.3 Streaming response

`streamGenerateContent` returns newline-delimited JSON objects (not SSE `data:` lines),
each structured identically to the non-streaming response but containing a partial
`candidates[0].content.parts[0].text`.

---

## 3. Approach A — OpenAI Compatibility Shim (Zero-Code)

Google publishes an OpenAI-compatible relay at:

```
https://generativelanguage.googleapis.com/v1beta/openai/
```

Point any OpenAI client at that base URL with a `GEMINI_API_KEY` and it works
without any Gemini-specific code in the router.

### 3.1 Using the shim with the Wildcard Proxy

Once `ProviderRegistry` and `ProxyService` exist (see `Wildcard_Provider_Proxy_Design.md`),
add Gemini as just another registered provider:

```properties
# application.properties
provider.gemini.base-url=https://generativelanguage.googleapis.com/v1beta/openai
provider.gemini.api-key=${GEMINI_API_KEY:}
provider.gemini.format=openai
```

A client request with model `gemini/gemini-2.0-flash` then routes:

```
Client → OpenAiController → DispatchService → ProxyService
       → generativelanguage.googleapis.com/v1beta/openai/chat/completions
```

No new code. Gemini's shim handles the translation.

### 3.2 Limitation

The shim only works for requests going *out* to Google. A client that speaks
the native Gemini format *inbound* (like the Gemini CLI or ADK SDK pointed at the
router) still needs a `GeminiController`.

---

## 4. Approach B — Native GeminiController

### 4.1 New endpoint mapping

```
POST /v1beta/models/{model}:generateContent          → synchronous
POST /v1beta/models/{model}:streamGenerateContent    → SSE stream
```

The model name is in the path, not the request body.

### 4.2 New classes

#### `GeminiRequest.java` (DTO)

```java
package net.blantz.airouter.gemini;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

public record GeminiRequest(
    List<GeminiContent> contents,
    @JsonProperty("generationConfig") GenerationConfig generationConfig
) {
    public record GeminiContent(String role, List<Part> parts) {
        public record Part(String text) {}
    }
    public record GenerationConfig(
        Double temperature,
        @JsonProperty("maxOutputTokens") Integer maxOutputTokens
    ) {}
}
```

#### `GeminiResponse.java` (DTO)

```java
package net.blantz.airouter.gemini;

import java.util.List;

public record GeminiResponse(List<Candidate> candidates) {
    public record Candidate(Content content, String finishReason) {
        public record Content(String role, List<Part> parts) {
            public record Part(String text) {}
        }
    }

    public static GeminiResponse of(String text) {
        return new GeminiResponse(List.of(
            new Candidate(
                new Candidate.Content("model",
                    List.of(new Candidate.Content.Part(text))),
                "STOP"
            )
        ));
    }
}
```

#### `GeminiAdapter.java`

Translates between Gemini and the internal prompt string that `DispatchService.dispatch()`
expects. (Mirrors the role `FormatAdapter` plays for OpenAI ↔ Anthropic.)

```java
package net.blantz.airouter.gemini;

import org.springframework.stereotype.Component;
import java.util.stream.Collectors;

@Component
public class GeminiAdapter {

    /** Flatten all content parts into a single prompt string. */
    public String toPrompt(GeminiRequest req) {
        return req.contents().stream()
            .flatMap(c -> c.parts().stream())
            .map(GeminiRequest.GeminiContent.Part::text)
            .collect(Collectors.joining("\n"));
    }

    /** Wrap the response text in the Gemini response envelope. */
    public GeminiResponse toResponse(String text) {
        return GeminiResponse.of(text);
    }
}
```

For full multi-turn memory: pass the full conversation to `ChatMemory` via
`SessionIdExtractor` (same pattern used by `OpenAiController`).

#### `GeminiController.java`

```java
package net.blantz.airouter.controller;

import net.blantz.airouter.gemini.*;
import net.blantz.protocol.interfaces.DispatchService;
import net.blantz.airouter.memory.SessionIdExtractor;
import org.springframework.web.bind.annotation.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import jakarta.servlet.http.HttpServletRequest;

@RestController
public class GeminiController {

    private static final Logger log = LoggerFactory.getLogger(GeminiController.class);

    private final DispatchService dispatch;
    private final GeminiAdapter   adapter;
    private final SessionIdExtractor sessionIds;

    public GeminiController(DispatchService dispatch,
                            GeminiAdapter adapter,
                            SessionIdExtractor sessionIds) {
        this.dispatch   = dispatch;
        this.adapter    = adapter;
        this.sessionIds = sessionIds;
    }

    /**
     * Synchronous: POST /v1beta/models/{model}:generateContent
     * Used by: Gemini CLI (non-streaming), ADK SDK (default)
     */
    @PostMapping("/v1beta/models/{model}:generateContent")
    public GeminiResponse generate(
            @PathVariable String model,
            @RequestBody  GeminiRequest body,
            HttpServletRequest httpReq) {

        String sessionId = sessionIds.extract(httpReq, body);
        String prompt    = adapter.toPrompt(body);
        log.info("GeminiController: model={} sessionId={}", model, sessionId);

        String reply = dispatch.dispatch(prompt, model, sessionId);
        return adapter.toResponse(reply);
    }

    /**
     * Streaming: POST /v1beta/models/{model}:streamGenerateContent
     * Used by: Gemini CLI (streaming mode), ADK streaming agents
     *
     * Gemini streaming returns newline-delimited JSON objects, not SSE.
     * Each object has the same structure as the non-streaming response.
     * Spring's ResponseBodyEmitter or a chunked transfer-encoding response works here.
     *
     * Initial implementation: return a single JSON object (non-progressive).
     * Upgrade path: integrate DispatchService streaming when FastAgent streaming
     * is available.
     */
    @PostMapping(value = "/v1beta/models/{model}:streamGenerateContent",
                 produces = "application/json")
    public GeminiResponse stream(
            @PathVariable String model,
            @RequestBody  GeminiRequest body,
            HttpServletRequest httpReq) {

        // Phase 1: single buffered response (valid; client handles it)
        return generate(model, body, httpReq);
    }
}
```

### 4.3 `SessionIdExtractor` — Gemini extension

`SessionIdExtractor` currently handles OpenAI `id` field, `X-Session-Id` header, and
Claude Code API-key hash. Add a Gemini overload:

```java
/** Gemini clients don't send a session ID; use IP + model as a proxy. */
public String extract(HttpServletRequest req, GeminiRequest body) {
    String xSession = req.getHeader("X-Session-Id");
    if (xSession != null && !xSession.isBlank()) return xSession;
    // Fallback: IP-based bucketing (Gemini CLI is typically a single user per host)
    return "gemini-" + req.getRemoteAddr();
}
```

### 4.4 Model name routing

The `{model}` path variable flows into `DispatchService.dispatch()` as the `modelHint`.
Routing follows the standard model-name lookup:

| Gemini path model | Resolved agent |
|---|---|
| `gemini-2.0-flash` | FastAgent (no match → default) |
| `gemini-2.5-pro` | FastAgent (or add a keyword mapping in `ClusterService`) |
| `planner` | PlannerAgent |
| `coder` | CoderAgent |
| `gemini/gemini-2.0-flash` | External Gemini via ProxyService (if provider registered) |

To hard-map a Gemini model name to a specific local agent, add a case in
`ClusterService.resolveSpecialistCategory()`.

---

## 5. Testing with Gemini CLI

### 5.1 What Gemini CLI is

Gemini CLI is Google's agentic terminal tool — the Claude Code equivalent for Gemini.
Released in 2025, it provides interactive chat, file context loading, MCP tool support,
and a 1-million-token context window.

```bash
# Install
npm install -g @google/gemini-cli
# or
brew install gemini-cli

# Authenticate (uses your Google account — free tier: 60 req/min, 1000 req/day)
gemini auth login

# Or use an API key from Google AI Studio
export GEMINI_API_KEY=your-key-here
```

### 5.2 Pointing Gemini CLI at the router

Gemini CLI reads `GEMINI_API_BASE_URL` (or equivalent config) to override the default
Google endpoint. Check the current config format:

```bash
gemini --help | grep -i base
```

If `GEMINI_API_BASE_URL` is supported:

```bash
export GEMINI_API_BASE_URL=http://10.0.1.251:8080
export GEMINI_API_KEY=local
gemini
```

This requires `GeminiController` to be implemented (Approach B above), since Gemini CLI
sends native Gemini-format requests to `/v1beta/models/{model}:generateContent`.

### 5.3 Testing against Google directly (no router changes needed)

While building the router support, test the Gemini CLI against Google's real API to
understand its wire format:

```bash
export GEMINI_API_KEY=your-key-here
gemini                                    # interactive REPL (Gemini 2.0 Flash default)
gemini -m gemini-2.5-pro                  # specific model
echo "What is RAG?" | gemini             # single-shot pipe

# File context — similar to Claude Code's file attachment
gemini "@src/main/java/net/blantz/airouter/tools/DispatchService.java review this interface"
```

### 5.4 Capturing the wire format for development

To see what Gemini CLI actually sends, run a local proxy between it and Google:

```bash
# mitmproxy on the router machine
pip install mitmproxy
mitmproxy --mode upstream:https://generativelanguage.googleapis.com \
          --listen-port 8888

# In another terminal
export GEMINI_API_BASE_URL=http://localhost:8888
export GEMINI_API_KEY=your-key-here
gemini "hello"
```

The mitmproxy UI (http://localhost:8081) shows the exact request/response JSON.
Use this to validate your `GeminiRequest`/`GeminiResponse` DTOs before wiring
`GeminiController` to `DispatchService`.

---

## 6. Testing with Google ADK CLI

### 6.1 What the ADK CLI is

Google's Agent Development Kit (`google-adk`) is a framework for building multi-agent
systems backed by Gemini. The Python package (`pip install google-adk`) includes an
`adk` CLI for running, evaluating, and serving agents locally.

A Java version also exists on Maven Central:

```xml
<!-- pom.xml / build.gradle dependency -->
<dependency>
    <groupId>com.google.adk</groupId>
    <artifactId>google-adk</artifactId>
    <version>1.4.0</version>
</dependency>
```

The `adk` CLI (Python) is what you'd use to *run* an ADK agent locally — not to *send*
requests to the router. Think of it as the development server for an ADK-built agent,
analogous to Spring Boot's `bootRun` for the router itself.

### 6.2 ADK CLI commands

```bash
pip install google-adk

# Run an agent in the interactive development UI (browser-based)
adk web                          # serves the dev UI at http://localhost:8000

# Run an agent as a REST API (OpenAI-compatible endpoint)
adk api_server                   # serves at http://localhost:8000

# Evaluate an agent against a test dataset
adk eval my_agent/ eval_data.json

# Deploy to Google Cloud
adk deploy cloud_run my_agent/
```

### 6.3 Connecting an ADK agent to the router

An ADK agent can use the router as its LLM backend by swapping the Gemini model
endpoint for the router's OpenAI-compatible interface:

```python
# Python ADK agent — points to the router instead of Google
import google.generativeai as genai
from google.adk.agents import LlmAgent

# The OpenAI shim approach: Gemini SDK can be pointed to Google's OpenAI relay,
# and the router's ProxyService forwards it. No native Gemini protocol needed.
agent = LlmAgent.builder() \
    .name("cluster_agent") \
    .model("openai/auto") \
    .instruction("You are a helpful assistant backed by a private LLM cluster.") \
    .build()
```

Or use the `openai` Python client directly from an ADK tool:

```python
from openai import OpenAI

client = OpenAI(
    base_url="http://10.0.1.251:8080/v1",
    api_key="local"
)
response = client.chat.completions.create(
    model="coder",
    messages=[{"role": "user", "content": "Review this function..."}]
)
```

### 6.4 Java ADK integration

Since the router is already a Spring Boot 3.5.3 / Java 21 app, the Java ADK library
(`com.google.adk:google-adk:1.4.0`) can be added as a dependency to build agents
that *consume* the router as a tool or backend — without running a separate Python process.

```gradle
// build.gradle
implementation 'com.google.adk:google-adk:1.4.0'
```

```java
// Example: an ADK agent that calls the router's MCP tools
import com.google.adk.agents.LlmAgent;
import com.google.adk.tools.McpTool;   // if ADK supports MCP natively

LlmAgent routerAgent = LlmAgent.builder()
    .name("router_backed_agent")
    .model("gemini-2.0-flash")
    .instruction("Use the private cluster tools for code review and image generation.")
    .tools(McpTool.from("http://10.0.1.251:8080/mcp"))
    .build();
```

---

## 7. Antigravity CLI — The Gemini CLI Successor

As of June 2026, Google is transitioning the terminal agent landscape:

| User tier | Tool | Status |
|---|---|---|
| Individual / free Google account | **Antigravity CLI** | Active migration target (replaces Gemini CLI) |
| Paid (Gemini Code Assist Standard/Enterprise) | Gemini CLI | Fully supported, no forced migration |

**Antigravity CLI** is a new, Go-based CLI built on Google's unified Antigravity agent
architecture. It retains everything Gemini CLI offered (MCP tool support, extensions, file
context, interactive REPL) and adds:

- **Multi-agent orchestration** — run a graph of cooperating agents from the terminal
- **Asynchronous background tasking** — fire off a long-running task and check back later,
  similar to how Claude Code handles background tool use
- Native Gemini wire format underneath (same `/v1beta/models/{model}:generateContent` API)

### 7.1 Install

```bash
# Go-based — single binary, no Node/Python runtime required
# (exact install path TBD as rollout completes; typical options:)
brew install google-antigravity        # if Homebrew tap is published
# or download the binary from the Google for Developers release page
antigravity --version
```

### 7.2 Pointing Antigravity CLI at the router

Like Gemini CLI, Antigravity CLI targets the Gemini API base URL. Override it to hit
the router's `GeminiController`:

```bash
export GEMINI_API_BASE_URL=http://10.0.1.251:8080
export GEMINI_API_KEY=local             # router ignores key validation on LAN
antigravity                             # interactive REPL backed by local cluster
```

Because Antigravity CLI speaks the same Gemini wire format as Gemini CLI, the
`GeminiController` in §4 handles it with no additional changes.

### 7.3 Multi-agent and async features

The multi-agent orchestration layer sits *above* the LLM API — Antigravity CLI coordinates
sub-agents at the CLI level, each of which makes independent requests to the Gemini endpoint.
From the router's perspective these arrive as normal `generateContent` calls; no special
handling is required. The cluster's existing agent pipeline (Planner → Coder → Critics)
naturally complements Antigravity's orchestration model.

The async background tasking feature works through a local task queue in the CLI — it does
not require SSE or long-poll support from the backend. The router's synchronous `generateContent`
response is sufficient.

### 7.4 Testing notes

```bash
# Single-shot test
echo "Review this Java method" | antigravity

# Multi-agent run (will spawn sub-agents — each hits /v1beta/models/{model}:generateContent)
antigravity --task "Analyze the DispatchService interface and suggest refactors"

# Confirm routing by tailing the router log
ssh brian@10.0.1.251 'tail -f ~/nohup.out | grep GeminiController'
```

---

## 8. Implementation Order

1. **Approach A first (no code):** add `provider.gemini.*` to `application.properties`
   after the wildcard proxy is implemented. Allows `gemini/gemini-2.0-flash` model prefix
   routing immediately.

2. **Validate Gemini wire format:** use mitmproxy or Wireshark between Gemini CLI and
   Google's real API to capture live request/response JSON. Confirm the DTOs in §4.2.

3. **Implement `GeminiRequest` / `GeminiResponse` DTOs.**

4. **Implement `GeminiAdapter`** — extract prompt, wrap reply.

5. **Implement `GeminiController`** — both endpoints; synchronous first, streaming later.

6. **Extend `SessionIdExtractor`** with the Gemini overload.

7. **Add Gemini model name mappings** in `ClusterService.resolveSpecialistCategory()` if
   local routing of `gemini-2.0-flash` → FastAgent is desired.

8. **Test with Gemini CLI or Antigravity CLI** pointed at `GEMINI_API_BASE_URL=http://10.0.1.251:8080`.
   Both speak the same wire format; Antigravity CLI is the preferred target for free-tier accounts.

9. **(Optional) Add streaming:** implement `streamGenerateContent` as newline-delimited
   JSON using `ResponseBodyEmitter` or `StreamingResponseBody`.

---

## 9. Security Notes

- Gemini API keys from Google are short-lived OAuth tokens when using `gemini auth login`,
  or static `GEMINI_API_KEY` strings from AI Studio. The router should validate any
  key-like header only if it implements its own auth layer; otherwise treat them as
  session identifiers, not secrets.
- The `GeminiController` accepts unauthenticated requests like the existing controllers —
  all access control is at the network level (LAN-only binding).
- Do not log `generationConfig` values that might contain user-provided parameters
  that could leak prompt details.
