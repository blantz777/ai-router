# Wildcard Provider Proxy — Inbound Interface Extension

> **⚠️ Status: SUPERSEDED (historical design proposal).** The `provider/model`-prefix wildcard
> described here was **not** implemented. External-provider routing instead landed via the
> **Backend Registry** (`Backend_Registry_Design.md`): cloud providers are first-class
> `backends[*]` entries with `type=openai|anthropic|gemini` and are resolved by plain model name
> with ordered failover — there is no `groq/…` prefix convention, no `ProviderRegistry`, and no
> `ProviderConfig`. The surviving piece is **`ProxyService`** (in `net.blantz.airouter.provider`),
> but its real signature is `forward(String prompt, BackendConfig backend, String modelHint,
> String sessionId)` — it forwards to a `BackendConfig`, not the `ProviderConfig` shown below.
> Gemini *inbound* support was later added natively (see `Gemini_Inbound_Design.md`), so §2.3's
> "one true gap" is also closed. The remainder of this document is retained for historical context
> only; do not treat its class designs or property blocks as current.

*Original proposal: add external-provider routing to the existing router without new inbound
controllers or client-side changes. A client selects a provider by prefixing the model name:
`groq/llama-3.3-70b-versatile` instead of `llama-3.3-70b-versatile`.*

---

## 1. Problem Statement

The router currently dispatches every request to one of the five local Ollama nodes.
There is no path to external cloud providers (Groq, Together AI, DeepSeek, OpenAI, etc.)
without adding bespoke controller or service code per provider.

Adding a `ProviderRegistry` and a `ProxyService` behind the existing `DispatchService`
interface gives the router three new capabilities:

- **External model access** — any OpenAI-compatible provider reachable from the M4 Mini.
- **Cloud fallback** — `dispatch()` can rewrite a failed local request as an external one.
- **Zero client changes** — all three existing inbound formats (OpenAI, Anthropic, Ollama)
  continue to work; only the model name string changes.

---

## 2. Inbound Protocol Coverage (Current and Future)

### 2.1 What's already covered

| Protocol | Endpoint | Used by |
|----------|----------|---------|
| OpenAI | `POST /v1/chat/completions` | Continue.dev, React/RN apps, most third-party tools |
| Anthropic | `POST /v1/messages` | Claude Code |
| Ollama | `POST /ollama/api/chat`, `POST /api/chat` | OpenWebUI, Ollama CLI |

### 2.2 What the wildcard adds

Every OpenAI-compatible provider (Groq, Together AI, DeepSeek, Mistral AI, real OpenAI,
vLLM, LM Studio, LocalAI, Perplexity) already speaks the same wire format as
`POST /v1/chat/completions`. No new inbound controller is needed — the existing
`OpenAiController` handles the request. Only `DispatchService` needs to learn about
external routes.

### 2.3 The one true gap — Gemini native format

Google AI Studio and Vertex AI SDKs send to a Gemini-specific endpoint
(`/v1beta/models/{model}:generateContent`) with a different JSON structure.
A `GeminiController` would be needed to support those clients natively.

**Workaround available today:** Google added an OpenAI-compatible shim at
`generativelanguage.googleapis.com/v1beta/openai/` — clients that use it speak OpenAI
format and the existing `OpenAiController` handles them without any changes.

---

## 3. Design

### 3.1 Model-name prefix convention

```
<provider>/<model-name>
```

Examples:

| Model string | Provider | Forwarded model |
|---|---|---|
| `groq/llama-3.3-70b-versatile` | Groq | `llama-3.3-70b-versatile` |
| `together/meta-llama/Llama-3-70b-chat-hf` | Together AI | `meta-llama/Llama-3-70b-chat-hf` |
| `deepseek/deepseek-coder` | DeepSeek | `deepseek-coder` |
| `openai/gpt-4o` | OpenAI (direct) | `gpt-4o` |
| `qwen2.5:7b` | Local cluster (no prefix) | *(existing routing)* |
| `auto` | Local cluster (default) | *(existing routing)* |

The slash is the delimiter. If no slash is present, existing local routing applies.

### 3.2 New application.properties block

```properties
# ── External provider registry ────────────────────────────────────────────────
# Each entry: provider.<alias>.base-url, .api-key, .format
# format: openai (default) | gemini | cohere
# API keys are read from environment variables; leave value empty to disable provider.
provider.groq.base-url=https://api.groq.com/openai/v1
provider.groq.api-key=${GROQ_API_KEY:}
provider.groq.format=openai

provider.together.base-url=https://api.together.xyz/v1
provider.together.api-key=${TOGETHER_API_KEY:}
provider.together.format=openai

provider.deepseek.base-url=https://api.deepseek.com/v1
provider.deepseek.api-key=${DEEPSEEK_API_KEY:}
provider.deepseek.format=openai

provider.mistral.base-url=https://api.mistral.ai/v1
provider.mistral.api-key=${MISTRAL_API_KEY:}
provider.mistral.format=openai

provider.openai.base-url=https://api.openai.com/v1
provider.openai.api-key=${OPENAI_API_KEY:}
provider.openai.format=openai
```

Environment variables are set on the M4 Mini before launching `run.sh`.
Providers whose API key is empty are silently ignored when resolving a request.

### 3.3 New classes

#### `ProviderConfig.java` (record)

```java
package net.blantz.airouter.provider;

public record ProviderConfig(
    String alias,
    String baseUrl,
    String apiKey,
    String format,   // "openai" | "gemini" | "cohere"
    String model     // set by ProviderRegistry.resolve(), not from properties
) {
    public ProviderConfig withModel(String m) {
        return new ProviderConfig(alias, baseUrl, apiKey, format, m);
    }
}
```

#### `ProviderRegistry.java`

```java
package net.blantz.airouter.provider;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;

@Component
@ConfigurationProperties(prefix = "provider")
public class ProviderRegistry {

    private Map<String, ProviderProperties> providers = new LinkedHashMap<>();

    /** Returns a resolved ProviderConfig if the model hint carries a known prefix. */
    public Optional<ProviderConfig> resolve(String modelHint) {
        if (modelHint == null || !modelHint.contains("/")) return Optional.empty();
        int slash = modelHint.indexOf('/');
        String alias = modelHint.substring(0, slash);
        String model = modelHint.substring(slash + 1);
        ProviderProperties p = providers.get(alias);
        if (p == null || p.apiKey() == null || p.apiKey().isBlank()) return Optional.empty();
        return Optional.of(new ProviderConfig(alias, p.baseUrl(), p.apiKey(), p.format(), model));
    }

    /** Returns all registered aliases — used to populate GET /v1/models. */
    public Map<String, ProviderProperties> getAll() { return providers; }

    // Getter/setter for @ConfigurationProperties binding
    public void setProviders(Map<String, ProviderProperties> p) { this.providers = p; }

    public record ProviderProperties(String baseUrl, String apiKey, String format) {}
}
```

#### `ProxyService.java`

```java
package net.blantz.airouter.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

@Service
public class ProxyService {

    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build();
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Forwards a plain-text prompt to an external OpenAI-compatible provider
     * and returns the response text.
     *
     * For streaming use forwardStream() — it pipes SSE chunks directly to
     * the SseEmitter without buffering the full response.
     */
    public String forward(String prompt, ProviderConfig config, String sessionId) {
        try {
            String body = mapper.writeValueAsString(Map.of(
                "model",    config.model(),
                "messages", new Object[]{ Map.of("role", "user", "content", prompt) }
            ));
            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(config.baseUrl() + "/chat/completions"))
                .header("Authorization", "Bearer " + config.apiKey())
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(120))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            // Parse choices[0].message.content from the OpenAI response
            return mapper.readTree(resp.body())
                         .path("choices").path(0).path("message").path("content").asText();
        } catch (Exception e) {
            throw new RuntimeException("External provider " + config.alias() + " failed: " + e.getMessage(), e);
        }
    }
}
```

### 3.4 Changes to `ClusterService.dispatch()`

Add the provider registry check as the first step — before the existing local routing:

```java
@Override
public String dispatch(String prompt, String modelHint, String sessionId) {

    // 1. External provider — model hint like "groq/llama-3.3-70b-versatile"
    Optional<ProviderConfig> external = providerRegistry.resolve(modelHint);
    if (external.isPresent()) {
        log.info("Routing to external provider: {} model: {}", 
                 external.get().alias(), external.get().model());
        return proxyService.forward(prompt, external.get(), sessionId);
    }

    // 2. Existing local routing (model name lookup, classifier, FastAgent default...)
    // ... unchanged ...
}
```

### 3.5 Advertising external models via `GET /v1/models`

Update `LocalConfig.getModelsList()` in `ClusterConfig` to include external providers:

```java
@Override
public String[][] getModelsList() {
    List<String[]> models = new ArrayList<>(List.of(
        new String[]{"auto",              "Default — routes to FastAgent"},
        new String[]{"planner",           "Mac Pro — llama3:70b"},
        new String[]{"coder",             "2018 Mac Mini — qwen2.5-coder:32b"},
        new String[]{"review",            "Intel Mini #1+#2 — parallel critics"},
        new String[]{"rag",               "M4 Mini — RAG pipeline + Qdrant"}
    ));
    // Append external providers
    providerRegistry.getAll().forEach((alias, p) ->
        models.add(new String[]{ alias + "/*", "External — " + p.baseUrl() }));
    return models.toArray(new String[0][]);
}
```

### 3.6 Streaming passthrough (future)

For SSE streaming, `ProxyService.forwardStream()` reads the external SSE response
line by line and pipes chunks directly to the Spring `SseEmitter`. Since the external
provider and the router both speak OpenAI SSE format, no translation is needed:

```java
http.sendAsync(req, HttpResponse.BodyHandlers.ofLines())
    .thenAccept(resp -> resp.body()
        .filter(line -> line.startsWith("data: "))
        .forEach(line -> {
            try { emitter.send(line); }
            catch (IOException e) { emitter.completeWithError(e); }
        }));
```

---

## 4. Cloud Fallback (Optional Extension)

Once the proxy path exists, `ClusterService.dispatch()` can use it as a fallback
when a local agent call fails:

```java
try {
    return fastAgent.chat(sessionId, prompt);
} catch (Exception e) {
    log.warn("FastAgent failed ({}), falling back to Groq", e.getMessage());
    ProviderConfig fallback = providerRegistry.resolve("groq/llama-3.3-70b-versatile")
        .orElseThrow(() -> e);
    return proxyService.forward(prompt, fallback, sessionId);
}
```

Configure the fallback provider in `application.properties`:

```properties
dispatch.fallback.provider=groq
dispatch.fallback.model=llama-3.3-70b-versatile
dispatch.fallback.enabled=true
```

---

## 5. Testing

### 5.1 Clients already available

**Claude Code** — already wired to the router via Anthropic format.
No changes needed; the model hint flows through `AnthropicController` →
`DispatchService` → `ProxyService` when a prefix is present.

```bash
export ANTHROPIC_BASE_URL=http://10.0.1.251:8080
export ANTHROPIC_API_KEY=local
claude
```

**Ollama CLI** — already works for local models. Less useful for testing the wildcard
because the Ollama CLI expects a model registered with its local daemon.

```bash
OLLAMA_HOST=http://10.0.1.251:8080 ollama run auto
```

### 5.2 Postman (already installed)

Fastest way to verify the endpoint mechanics before wiring up a full client.

Request:

```
POST http://10.0.1.251:8080/v1/chat/completions
Content-Type: application/json
Authorization: Bearer local

{
  "model": "groq/llama-3.3-70b-versatile",
  "messages": [{ "role": "user", "content": "What is 2+2?" }]
}
```

Swap the `model` field to test different providers and prefix aliases.
Save as a Postman collection with one request per provider.

### 5.3 Continue.dev (already configured in IntelliJ)

Add entries to `~/.continue/config.json` — one per provider to test:

```json
{
  "models": [
    {
      "title": "Private Cluster (local)",
      "provider": "openai",
      "model": "auto",
      "apiBase": "http://10.0.1.251:8080/v1",
      "apiKey": "local"
    },
    {
      "title": "Groq via Router",
      "provider": "openai",
      "model": "groq/llama-3.3-70b-versatile",
      "apiBase": "http://10.0.1.251:8080/v1",
      "apiKey": "local"
    },
    {
      "title": "DeepSeek via Router",
      "provider": "openai",
      "model": "deepseek/deepseek-coder",
      "apiBase": "http://10.0.1.251:8080/v1",
      "apiKey": "local"
    }
  ]
}
```

All three hit the same `OpenAiController` — the model string is the only variable.

### 5.4 `llm` CLI (install once, fastest terminal test)

Simon Willison's `llm` tool is the best CLI option for testing arbitrary model names
from the terminal without a UI.

```bash
pip install llm
```

Basic test:

```bash
llm chat \
  --base-url http://10.0.1.251:8080/v1 \
  --key local \
  -m groq/llama-3.3-70b-versatile
```

Single-shot (non-interactive):

```bash
echo "Explain RAG in one sentence" | llm \
  --base-url http://10.0.1.251:8080/v1 \
  --key local \
  -m groq/llama-3.3-70b-versatile
```

Useful for scripting a sweep across providers:

```bash
for MODEL in "groq/llama-3.3-70b-versatile" "deepseek/deepseek-coder" "auto"; do
  echo "=== $MODEL ==="
  echo "What is 2+2?" | llm --base-url http://10.0.1.251:8080/v1 --key local -m "$MODEL"
done
```

### 5.5 Other CLI options

**`aichat`** — written in Rust, fast startup, REPL and pipe modes.
Configure in `~/.config/aichat/config.yaml`:

```yaml
model: openai:groq/llama-3.3-70b-versatile
clients:
  - type: openai
    api_base: http://10.0.1.251:8080/v1
    api_key: local
```

**`mods`** (Charm.sh) — clean output, good for piping source files:

```bash
brew install charmbracelet/tap/mods

OPENAI_API_BASE=http://10.0.1.251:8080/v1 \
OPENAI_API_KEY=local \
mods --model groq/llama-3.3-70b-versatile "review this code" < MyClass.java
```

**Gemini CLI** — Google's agentic CLI tool (2025), similar in scope to Claude Code.
Speaks native Gemini format; would require a `GeminiController` on the router to
connect. Worth watching as a peer to Claude Code for future comparison.

---

## 6. Implementation Order

1. Add `provider.*` block to `application.properties` (with env-var placeholders).
2. Create `ProviderConfig` record.
3. Create `ProviderRegistry` with `@ConfigurationProperties`.
4. Create `ProxyService` with `forward()`.
5. Inject `ProviderRegistry` and `ProxyService` into `ClusterService`; add the prefix
   check as the first step in `dispatch()`.
6. Update `LocalConfig.getModelsList()` to include external providers.
7. Test with Postman (raw request), then Continue.dev, then `llm` CLI.
8. (Optional) Add `forwardStream()` to `ProxyService` and wire into the SSE paths
   in `AnthropicService` and `OpenAiService`.
9. (Optional) Add cloud fallback config and retry logic in `ClusterService`.

---

## 7. Security Notes

- External API keys are never sent to clients. They live in environment variables on
  the M4 Mini and are loaded at startup.
- The router does not act as an open HTTP proxy — only registered provider aliases are
  reachable. Arbitrary `X-Forward-To` headers are not supported.
- If a provider alias has a blank API key, `ProviderRegistry.resolve()` returns
  `Optional.empty()` and the request falls through to local routing rather than failing.
