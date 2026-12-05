# Backend Registry Design

> **Historical design document.** The registry was implemented as described, but the examples
> below use the cluster topology and models of the time (Mac Pro, M4 Mini, 2018 Mac Mini — none of
> which are in the cluster now) and the pre-3.0 `DispatchService` seam, which frontend-protocols
> 3.0 replaced with the `ChatBackend` SPI. For the current configuration see
> `src/main/resources/backends.properties` and `~/git/ai/cluster-build/config/cluster.properties`;
> roles are `brainiac | plan | code | review | rag | fast | vision`.
>
> Two other differences from the code as it is now:
>
> - **Class names.** The runtime record is `BackendEntry`, not `BackendConfig`. `BackendConfig`
>   is now the `@ConfigurationProperties` holder for the `backends[*]` entries (the role this
>   document gives `BackendProperties` and `BackendsConfiguration`).
> - **`resolve` ordering.** `BackendRegistry.resolve` puts a backend whose `default-model` is the
>   requested model first, because it has that model warm. The other healthy backends follow in
>   configured order. The sketch in section 3.4 shows the configured order only.

*Replaces the static `modelAliasRegistry` bean with a dynamic, backend-aware model
index that discovers available models at runtime, supports multiple backend types
(Ollama, OpenAI-compatible, Anthropic, Gemini), and routes with ordered failover.*

---

## 1. Motivation

The previous routing used a hard-coded `Map<String, String>` in `ClusterConfig`:

- Adding a new model to a cluster node required editing source code and redeploying.
- Model names like `claude-sonnet-4-6` were mapped to specialist agents, which
  was semantically wrong — Claude Code sends those names as self-identification,
  not as routing instructions.
- Only Ollama backends were supported.
- The routing table grew unbounded as more model names needed coverage.

**Goal:** if the client requests a model the cluster has, use it; otherwise fall back
to FastAgent. New models appear automatically when added to any node.

---

## 2. Core Concepts

### 2.1 BackendType

```java
public enum BackendType {
    OLLAMA,      // Ollama server — model discovery: GET /api/tags
    OPENAI,      // OpenAI-compatible API — discovery: GET /v1/models
    ANTHROPIC,   // Anthropic API — discovery: GET /v1/models
    GEMINI       // Google Gemini API — discovery: GET /v1beta/models
}
```

### 2.2 BackendConfig (record)

Immutable view of a configured backend, used at runtime:

```java
public record BackendConfig(
    String      id,             // unique key — "macpro", "groq", etc.
    String      url,            // base URL of the backend
    BackendType type,           // protocol family
    String      role,           // "plan" | "code" | "review" | "rag" | "fast"
                                //   meaningful for OLLAMA; ignored for cloud backends
    String      apiKey,         // auth token (blank for local Ollama)
    String      label,          // human-readable display name
    String      defaultModel,   // primary model for this backend (used by LangChain4j agents + warmup)
    String      timeout         // request timeout string, e.g. "120s"
) {}
```

`role` tells dispatch which LangChain4j `@AiService` to use when a model is found on
this backend. For non-Ollama backends, dispatch always uses `ProxyService`.

### 2.3 BackendProperties (mutable, for Spring binding)

Spring's `@ConfigurationProperties` list-binding requires a mutable POJO:

```java
public class BackendProperties {
    private String id, url, type, role, apiKey, label, defaultModel, timeout;
    // ... getters/setters ...

    public BackendConfig toConfig() {
        return new BackendConfig(
            id, url,
            BackendType.valueOf(type.toUpperCase()),
            role != null ? role : "fast",
            apiKey != null ? apiKey : "",
            label != null ? label : id,
            defaultModel != null ? defaultModel : "",
            timeout  != null ? timeout  : "120s"
        );
    }
}
```

### 2.4 BackendsConfiguration (Spring binding container)

```java
@Component
@ConfigurationProperties(prefix = "")
public class BackendsConfiguration {
    private List<BackendProperties> backends = new ArrayList<>();
    // getter/setter

    public Optional<BackendProperties> findById(String id) { ... }
    public Optional<BackendProperties> findByRole(String role) { ... }
}
```

---

## 3. BackendRegistry

`BackendRegistry` owns three data structures. The thread-safety model for each is
chosen deliberately:

### 3.1 Data structures and their thread-safety guarantees

```
┌───────────────────────────────────────────────────────────────────────┐
│  modelIndex                                                           │
│  volatile Map<String, List<String>>  (model name → ordered backend IDs) │
│                                                                       │
│  Writer: refresh thread only — builds a complete new Map, then swaps  │
│          the reference with a single volatile write.                  │
│  Reader: dispatch threads — volatile read gives a complete, consistent │
│          snapshot; no partial state is ever visible.                  │
└───────────────────────────────────────────────────────────────────────┘
┌───────────────────────────────────────────────────────────────────────┐
│  healthMap                                                            │
│  final ConcurrentHashMap<String, AtomicBoolean>                      │
│          (backend ID → healthy flag)                                  │
│                                                                       │
│  Structure: fixed after construction — one AtomicBoolean per backend. │
│             The map itself is never structurally modified after init. │
│  Writers: refresh thread (on health change) AND dispatch threads      │
│           (on request failure — markUnhealthy).                       │
│  Reader:  dispatch threads — ConcurrentHashMap.get() is safe;        │
│           AtomicBoolean.get() is atomic.                              │
└───────────────────────────────────────────────────────────────────────┘
┌───────────────────────────────────────────────────────────────────────┐
│  backendById                                                          │
│  final Map<String, BackendConfig>  (backend ID → immutable config)   │
│                                                                       │
│  Written once at construction, never modified.                        │
│  Safe to read from any thread without synchronization.                │
└───────────────────────────────────────────────────────────────────────┘
```

The combination of a **volatile reference to an immutable snapshot** (for the model
index) with a **pre-populated ConcurrentHashMap of AtomicBooleans** (for health) gives
correct behaviour without locks:

- Dispatch reads `modelIndex` (one volatile read → consistent snapshot), filters by
  health (ConcurrentHashMap + AtomicBoolean reads), and attempts backends in order.
- A stale read is acceptable: if health changed between the index read and the health
  check, the worst outcome is either trying an unhealthy backend (caught by the
  try/catch) or skipping a backend that just became healthy (it will be used on the
  next request). Neither causes data corruption.

### 3.2 Refresh lifecycle

```
@PostConstruct → refresh()   ← blocking; models available before first request
@Scheduled(fixedRate=${backends.refresh-interval-ms:300000}) → refresh()
POST /api/admin/refresh      → refresh()   ← manual trigger after ollama pull
```

**Refresh algorithm:**

```
for each backend in declaration order:
    try:
        models = discoverModels(backend)   ← type-specific HTTP call
        for each model:
            append backend.id to newIndex[model]
        healthMap[backend.id].set(true)
        log.info "discovered N models"
    catch:
        healthMap[backend.id].set(false)
        log.warn "unreachable — keeping last-known model list"
        // last-known models remain in the NEW index only if they were
        // re-inserted on a previous successful refresh cycle.
        // On failure: backend's models are NOT added to the new index.

this.modelIndex = unmodifiableMap(newIndex)   ← atomic volatile swap
```

**On backend failure during refresh:** the backend's models are absent from the new
index. Dispatch won't attempt the backend for those models until the next successful
refresh. This is the safest behaviour — a down node's models should not be presented
to users.

### 3.3 Model discovery per backend type

| BackendType | Endpoint | Response key |
|---|---|---|
| `OLLAMA` | `GET /api/tags` | `models[*].name` |
| `OPENAI` | `GET /v1/models` | `data[*].id` |
| `ANTHROPIC` | `GET /v1/models` | `data[*].id` |
| `GEMINI` | `GET /v1beta/models?key={apiKey}` | `models[*].name` (strip `models/` prefix) |

Discovery timeout: 10 seconds. If a backend doesn't respond in time, it's treated as
unreachable for this refresh cycle.

### 3.4 Resolve and failover

```java
/** Called by ClusterService.dispatch() after short-alias check. */
public List<BackendConfig> resolve(String modelName) {
    // Single volatile read — gets a consistent snapshot of the index
    List<String> ids = modelIndex.get(modelName);
    if (ids == null) return List.of();

    // Filter to healthy backends, preserving declaration order
    return ids.stream()
        .filter(id -> healthMap.get(id).get())   // AtomicBoolean.get()
        .map(backendById::get)
        .filter(Objects::nonNull)
        .toList();
}

/** Called by ClusterService when a request to a backend fails at dispatch time. */
public void markUnhealthy(String backendId) {
    AtomicBoolean flag = healthMap.get(backendId);
    if (flag != null) flag.set(false);
}
```

---

## 4. Dispatch Logic (ClusterService)

The dispatch sequence becomes a clean three-step pipeline:

```java
@Override
public String dispatch(String prompt, String modelHint, String sessionId) {
    final String sid = (sessionId != null) ? sessionId : UUID.randomUUID().toString();

    // ── MCP tool detection (unchanged) ────────────────────────────────────────
    // ... existing tool detection code ...

    // ── Step 1: Short role aliases (static, 9 entries) ────────────────────────
    if (modelHint != null) {
        String role = SHORT_ALIASES.get(modelHint.toLowerCase());
        if ("auto".equals(role)) {
            // classify then route by category (code/plan/review/rag/strong/fast)
            return routeByCategory(promptClassifier.classify(prompt), sid, prompt);
        }
        if (role != null && !role.equals("fast")) {
            return routeByCategory(role, sid, prompt);   // plan/code/review/rag/strong
        }
        // "fast" / null alias → fall through to step 2
    }

    // ── Step 2: Dynamic model registry ────────────────────────────────────────
    if (modelHint != null) {
        List<BackendConfig> candidates = backendRegistry.resolve(modelHint);
        for (BackendConfig backend : candidates) {
            try {
                return dispatchToBackend(backend, prompt, sid, modelHint);
            } catch (Exception e) {
                log.warn("Backend '{}' failed for model '{}', trying next: {}",
                         backend.id(), modelHint, e.getMessage());
                backendRegistry.markUnhealthy(backend.id());
            }
        }
        if (!candidates.isEmpty()) {
            log.warn("All backends for model='{}' failed — falling back to FastAgent", modelHint);
        } else {
            log.debug("Model '{}' not in registry — routing to FastAgent", modelHint);
        }
    }

    // ── Step 3: Default ───────────────────────────────────────────────────────
    return fastAgent.chat(sid, prompt);
}

private String dispatchToBackend(BackendConfig backend, String prompt,
                                 String sid, String modelHint) {
    return switch (backend.type()) {
        case OLLAMA -> routeByCategory(backend.role(), sid, prompt);
        case OPENAI, ANTHROPIC, GEMINI -> proxyService.forward(prompt, backend, modelHint, sid);
    };
}
```

### 4.1 Short alias map (static constant, replaces modelAliasRegistry bean)

```java
private static final Map<String, String> SHORT_ALIASES = Map.of(
    "planner",   "plan",
    "coder",     "code",
    "critic",    "review",
    "review",    "review",
    "rag",       "rag",
    "documents", "rag",
    "strong",    "strong",
    "fast",      "fast",
    "auto",      "auto"
);
```

`auto` maps to its own marker rather than to `fast`: in `dispatch()` it triggers the
`PromptClassifier` and routes by the classified category (`code`/`plan`/`review`/`rag`/
`strong`/`fast`). The `fast` alias falls through (the registry won't find it) and lands on
FastAgent.

Claude model names (`claude-sonnet-4-6`, etc.) are **not** in this map and are not
expected to appear in any backend's model list. They fall through to FastAgent,
which is correct — Claude Code sends these as self-identification strings.

---

## 5. Properties Structure

`application.properties` is restructured. The `backends[*].*` block becomes the
single authoritative source for all backend configuration:

```properties
# ── Backend registry ──────────────────────────────────────────────────────────
# One entry per backend source, in failover-priority order (index 0 = highest).
# type:          ollama | openai | anthropic | gemini
# role:          plan | code | review | rag | fast  (Ollama only; ignored for cloud)
# default-model: the model this backend's LangChain4j agent is configured for;
#                also the model warmed up at startup.
# api-key:       leave blank for local Ollama; use ${ENV_VAR:} for cloud providers.
# timeout:       request timeout for OllamaChatModel bean and warmup calls.

backends[0].id=macpro
backends[0].url=http://10.0.1.250:11434
backends[0].type=ollama
backends[0].role=plan
backends[0].label=Mac Pro
backends[0].default-model=llama3.2
backends[0].timeout=180s

backends[1].id=mini3
backends[1].url=http://10.0.1.248:11434
backends[1].type=ollama
backends[1].role=code
backends[1].label=2018 Mac Mini
backends[1].default-model=qwen2.5-coder:7b
backends[1].timeout=600s

backends[2].id=mini1
backends[2].url=http://10.0.1.251:11434
backends[2].type=ollama
backends[2].role=review
backends[2].label=Critic 1 - M4 Mini
backends[2].default-model=qwen2.5:7b
backends[2].timeout=180s

backends[3].id=mini2
backends[3].url=http://10.0.1.251:11434
backends[3].type=ollama
backends[3].role=review
backends[3].label=Critic 2 - M4 Mini
backends[3].default-model=qwen2.5:7b
backends[3].timeout=180s

backends[4].id=m4
backends[4].url=http://10.0.1.251:11434
backends[4].type=ollama
backends[4].role=fast
backends[4].label=M4 Mini
backends[4].default-model=qwen2.5:7b
backends[4].timeout=180s

# Refresh interval (ms). 300 000 = 5 minutes.
backends.refresh-interval-ms=300000

# Example cloud backend (uncomment and set env var to enable):
# backends[5].id=groq
# backends[5].url=https://api.groq.com/openai/v1
# backends[5].type=openai
# backends[5].api-key=${GROQ_API_KEY:}
# backends[5].label=Groq Cloud
```

### 5.1 What's removed from properties

```
# REMOVED — replaced by backends[*].*
cluster.macpro.url
cluster.macpro.model
cluster.macpro.timeout
cluster.mini1.url / .model / .timeout
cluster.mini2.url / .model / .timeout
cluster.mini3.url / .model / .timeout
registry.enabled
registry.log-misses
```

`langchain4j.ollama.chat-model.*` (fast model auto-config) is kept unchanged since
it drives the Spring Boot Ollama starter; `ClusterConfig` reads it from the
`backends` list by finding the entry with `role=fast`.

---

## 6. Changes to Existing Classes

### ClusterConfig.java

- **Remove:** `@Value` fields for `cluster.macpro.*`, `cluster.mini*.` etc.
- **Remove:** `modelAliasRegistry()` @Bean method.
- **Add:** inject `BackendsConfiguration`; derive OllamaChatModel beans from it by
  finding backends by ID or role.
- **Update:** `getModelsList()` delegates to `backendRegistry.allModels()`.
- **Update:** `getDefaultModelUrl/Name/Timeout()` reads the `role=fast` backend from
  the registry instead of hard-coded `@Value` fields.

### ClusterService.java

- **Remove:** `@Autowired Map<String, String> modelAliasRegistry`.
- **Remove:** `@Value registry.enabled` and `@Value registry.log-misses`.
- **Keep:** `resolveSpecialistCategory()` — still present (a `DispatchService` override used by the
  Anthropic/OpenAI streaming paths to decide synchronous vs. live-stream dispatch).
- **Add:** `@Autowired BackendRegistry backendRegistry`.
- **Add:** `private static final Map<String,String> SHORT_ALIASES` constant.
- **Update:** `dispatch()` — three-step logic described in §4.
- **Update:** `routeByCategory()` and `agentLabel()` — unchanged; still the switch
  over category strings.

### ModelWarmupService.java

- **Remove:** all `@Value` fields for individual node URLs and model names.
- **Add:** inject `BackendRegistry`.
- **Update:** `warmUp()` — iterates `backendRegistry.ollamaBackends()` to get the
  list of URLs and default-model names to warm up. Non-Ollama backends are skipped
  (cloud providers don't need pre-warming).

---

## 7. New Files

| File | Purpose |
|------|---------|
| `registry/BackendType.java` | Enum: OLLAMA, OPENAI, ANTHROPIC, GEMINI |
| `registry/BackendConfig.java` | Immutable record used at runtime |
| `registry/BackendProperties.java` | Mutable POJO for `@ConfigurationProperties` binding |
| `registry/BackendsConfiguration.java` | `@ConfigurationProperties` list container + finder methods |
| `registry/BackendRegistry.java` | Model index, health map, refresh scheduler, resolve/markUnhealthy |
| `controller/AdminController.java` | `POST /api/admin/refresh` — manual registry refresh trigger |

---

## 8. GET /v1/models Behaviour

`ClusterConfig.getModelsList()` calls `backendRegistry.allModels()`, which returns the
union of all models discovered from all healthy backends. The list grows automatically
when models are pulled on any node and the next refresh runs. The format is
`{id, description}` where `description` identifies the owning backend.

Example response after a refresh:

```json
{
  "data": [
    {"id": "llama3.2",            "description": "Mac Pro"},
    {"id": "llama3.2:1b",         "description": "Mac Pro"},
    {"id": "qwen2.5-coder:7b",    "description": "2018 Mac Mini"},
    {"id": "qwen2.5:7b",          "description": "M4 Mini"},
    {"id": "x/flux2-klein:4b",    "description": "M4 Mini"},
    {"id": "planner",             "description": "Shortcut → plan"},
    {"id": "coder",               "description": "Shortcut → code"},
    {"id": "auto",                "description": "Default — PromptClassifier selects route"}
  ]
}
```

---

## 9. Failover Summary

```
Request arrives with model="qwen2.5:7b"
  │
  ├─ Step 1: SHORT_ALIASES.get("qwen2.5:7b") → null (not a role alias)
  │
  ├─ Step 2: backendRegistry.resolve("qwen2.5:7b")
  │            → [mini1 (healthy=true), mini2 (healthy=true)]
  │            (both critic backends serve qwen2.5:7b; mini1 is first = preferred)
  │
  ├─ Try mini1 (role=review) → routeByCategory("review", ...) → parallelCriticReview()
  │     ✓ success → return result
  │
  │  [if mini1 had failed:]
  ├─ markUnhealthy("mini1")
  ├─ Try mini2 (role=review) → parallelCriticReview()
  │     ✓ success → return result
  │
  │  [if both failed:]
  └─ log.warn "All backends failed" → fastAgent.chat()   ← safe default
```
