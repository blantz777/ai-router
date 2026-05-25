# PRIVATE AI CLUSTER
## LangChain4j Router — Model Alias Registry
### Addendum to LC4j Router Design Document — v2

---

# Overview

This addendum describes the changes required to add a model alias registry to the LangChain4j
router. The registry translates incoming model name strings — whether Anthropic model names sent
by Claude Code, Ollama model names sent by OpenWebUI or Continue.dev, or custom aliases —
directly to the correct routing category, bypassing the classifier entirely when a match is found.

This is a targeted change to three files: `ClusterConfig.java`, `RouterController.java`, and
`application.properties`. No changes are required to any agent interface, ChatMemory
configuration, or FormatAdapter.

The registry is checked first on every request. If no match is found the existing
classifier-based routing runs as normal. The two mechanisms complement each other rather than
replace each other.

---

# A1. Why a Model Alias Registry

Claude Code sends an Anthropic model name in the `model` field of every request — for example
`claude-sonnet-4-6` or `claude-haiku-4-5`. Two problems follow from ignoring this:

- Claude Code's internal housekeeping calls (context summarisation, tool-use decisions,
  sub-agent steps) always use specific model names. If those names have no alias, the classifier
  handles them as unknown prompts and may route them incorrectly.
- Clients that know exactly which model they want — OpenWebUI users selecting from a model
  dropdown, or Continue.dev configured with a specific model name — currently pay the latency
  cost of the classifier even though the answer is already in the request.

The registry solves both by providing a deterministic, zero-latency lookup before the classifier
runs.

---

# A2. The Alias Map

The registry maps model name strings to routing categories (`plan`, `code`, `review`, `rag`,
`fast`). These are the same category strings the classifier produces, so the existing
`routeByCategory()` dispatch logic handles both paths identically.

## A2.1 Anthropic model name mappings

The mapping follows the principle that Anthropic's model tiers correspond naturally to the
cluster's capability tiers: Opus (heaviest) → 70B Planner, Sonnet (mid-tier) → 32B Coder,
Haiku (fastest) → 8B Fast agent on Exo.

| Anthropic model name | Category | Node | Rationale |
|---|---|---|---|
| claude-opus-4-5 | plan | Mac Pro | Heaviest Claude → heaviest local model |
| claude-opus-4-6 | plan | Mac Pro | Future Opus release — same mapping |
| claude-sonnet-4-5 | code | 2018 Mini | Mid-tier Claude → 32B coder |
| claude-sonnet-4-6 | code | 2018 Mini | Current Sonnet — already aliased |
| claude-haiku-4-5 | fast | M4 Mini | Lightest Claude → fast 8B on Exo |

Add new Anthropic model names to the map as they are released. The fallback for any
unrecognised name is the classifier, so omissions degrade gracefully.

## A2.2 Ollama model name mappings

| Ollama model name | Category | Node | Role |
|---|---|---|---|
| llama3:70b | plan | Mac Pro | Planner agent |
| llama3:70b-q4_k_m | plan | Mac Pro | Planner agent (explicit quant) |
| qwen2.5-coder:32b | code | 2018 Mini | Coder agent |
| qwen2.5-coder:32b-q4 | code | 2018 Mini | Coder agent (explicit quant) |
| mistral:7b | review | Intel Mini #1 | Critic review (both critics run in parallel) |
| deepseek-coder:6.7b | review | Intel Mini #2 | Critic review (both critics run in parallel) |
| llama3.2:8b | fast | M4 Mini | Fast agent / RAG |

## A2.3 Shortcut aliases

These convenience names allow direct routing without a model name:

| Alias | Category |
|---|---|
| planner | plan |
| coder | code |
| critic, review | review |
| rag, documents | rag |
| fast | fast |

---

# A3. Required Code Changes

## A3.1 ClusterConfig.java

Add a `@Bean` that builds and exposes the registry as a `Map<String, String>` (model name →
category). This is a deliberate simplification from the raw-`ChatLanguageModel` approach in the
original addendum: mapping to category strings means the existing `@AiService` agents handle
dispatch, preserving system prompts and session memory automatically.

```java
@Bean
public Map<String, String> modelAliasRegistry() {
    return Map.ofEntries(
        // ── Anthropic model names ──────────────────────────────────────────
        Map.entry("claude-opus-4-5",   "plan"),
        Map.entry("claude-opus-4-6",   "plan"),
        Map.entry("claude-sonnet-4-5", "code"),
        Map.entry("claude-sonnet-4-6", "code"),
        Map.entry("claude-haiku-4-5",  "fast"),
        // ── Ollama model names ─────────────────────────────────────────────
        Map.entry("llama3:70b",             "plan"),
        Map.entry("llama3:70b-q4_k_m",      "plan"),
        Map.entry("qwen2.5-coder:32b",      "code"),
        Map.entry("qwen2.5-coder:32b-q4",   "code"),
        Map.entry("mistral:7b",             "review"),
        Map.entry("deepseek-coder:6.7b",    "review"),
        Map.entry("llama3.2:8b",            "fast"),
        // ── Shortcut aliases ───────────────────────────────────────────────
        Map.entry("planner",   "plan"),
        Map.entry("coder",     "code"),
        Map.entry("critic",    "review"),
        Map.entry("review",    "review"),
        Map.entry("rag",       "rag"),
        Map.entry("documents", "rag"),
        Map.entry("fast",      "fast")
    );
}
```

`Map.ofEntries()` is used because `Map.of()` accepts a maximum of 10 entries. The map is
immutable — entries cannot be added at runtime without a restart.

> **Implementation note:** The addendum originally proposed `Map<String, ChatLanguageModel>` so
> the registry could call the raw model directly (bypassing `@AiService` system prompts). The
> implementation uses `Map<String, String>` (category strings) instead, so all dispatch still
> flows through the existing `@AiService` agents. This preserves system prompts and session
> memory wiring for all paths, including Anthropic-format requests from Claude Code.

## A3.2 RouterController.java

Inject `modelAliasRegistry` and `@Value` the three registry control properties. Refactor
`dispatch()` to check the registry first, then fall back to the classifier. Extract a
`routeByCategory()` helper that both paths share.

```java
@Autowired
private Map<String, String> modelAliasRegistry;

@Value("${registry.enabled:true}")
private boolean registryEnabled;

@Value("${registry.fallback:classifier}")
private String registryFallback;

@Value("${registry.log-misses:true}")
private boolean registryLogMisses;

private String dispatch(String prompt, String modelHint, String sessionId) {
    final String sid = (sessionId != null) ? sessionId : UUID.randomUUID().toString();

    // 1. Registry lookup — zero latency, no inference
    if (registryEnabled && modelHint != null) {
        String category = modelAliasRegistry.get(modelHint.toLowerCase());
        if (category != null) {
            log.debug("Registry hit: '{}' → '{}' (session={})", modelHint, category, sid);
            return routeByCategory(category, sid, prompt);
        }
        if (registryLogMisses) {
            log.info("Registry miss for model '{}' — falling back to {}", modelHint, registryFallback);
        }
    }

    // 2. Classifier-based routing
    String category;
    try {
        category = fastAgent.classify(prompt).trim().toLowerCase();
    } catch (Exception e) {
        log.warn("Classification failed, falling back to fast agent: {}", e.getMessage());
        category = "fast";
    }
    log.debug("Classifier routed to '{}' (session={})", category, sid);
    return routeByCategory(category, sid, prompt);
}

private String routeByCategory(String category, String sid, String prompt) {
    return switch (category) {
        case "code"   -> coderAgent.code(sid, prompt);
        case "plan"   -> plannerAgent.plan(sid, prompt);
        case "review" -> parallelCriticReview(sid, prompt);
        case "rag"    -> ragAgent.answer(sid, prompt);
        default       -> fastAgent.chat(sid, prompt);
    };
}
```

The static `PLANNER_ALIASES`, `CODER_ALIASES`, etc. Sets are removed — the registry subsumes
them entirely.

## A3.3 application.properties

```properties
# ── Model alias registry ──────────────────────────────────────────────────────
registry.enabled=true
registry.fallback=classifier
registry.log-misses=true
```

`registry.log-misses=true` during initial deployment makes it easy to discover model names
Claude Code sends internally. Check the logs after a day of normal use and add any missing
aliases.

---

# A4. Exposing the Registry to OpenWebUI

Update `GET /v1/models` to return registry keys so OpenWebUI can populate its model dropdown.
Add `GET /ollama/api/tags` to serve the same list in Ollama wire format.

```java
@GetMapping("/v1/models")
public ResponseEntity<ObjectNode> listModels() {
    // Build from registry keys rather than a hardcoded list
    ...
}

@GetMapping("/ollama/api/tags")
public ResponseEntity<ObjectNode> ollamaModelTags() {
    // Ollama format: { "models": [{ "name": "...", "modified_at": "...", "size": 0 }] }
    ...
}
```

When OpenWebUI calls `/ollama/api/tags`, all registry keys appear as selectable models. The user
picks `qwen2.5-coder:32b`, the registry routes it directly to the 2018 Mac Mini, and the
classifier is never invoked.

---

# A5. Validation

After deploying the registry, verify each alias routes to the correct node by watching Ollama
logs on each machine:

```bash
# Mac Pro — should receive requests for claude-opus-4-x and llama3:70b
journalctl -u ollama -f | grep 'model'

# 2018 Mini — should receive claude-sonnet-4-x and qwen2.5-coder:32b
journalctl -u ollama -f | grep 'model'

# M4 Mini — should receive claude-haiku-4-x and llama3.2:8b (check Exo logs)
```

Send a test request for each alias from the router machine:

```bash
curl http://10.0.1.251:8080/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -d '{"model":"claude-opus-4-5","messages":[{"role":"user","content":"say hi"}]}'
```

The response should arrive from the Mac Pro (llama3:70b). Repeat for each alias.

---

# A6. Project Structure Changes

No new files. The two modified files are:

| File | Change |
|---|---|
| `config/ClusterConfig.java` | Add `modelAliasRegistry()` `@Bean` returning `Map<String, String>` |
| `router/RouterController.java` | Inject registry; refactor `dispatch()` to use registry-first lookup; extract `routeByCategory()`; update `GET /v1/models`; add `GET /ollama/api/tags` |

---

# A7. Implementation Order

Insert after `ClusterConfig.java` in the existing implementation order:

1. `ClusterConfig.java` — add `modelAliasRegistry()` bean after all model beans are defined
2. `application.properties` — add `registry.*` properties
3. `RouterController.java` — inject registry, refactor dispatch, add endpoints
4. Manual validation — test each alias per Section A5

---

# A8. Ollama-Compatible Interface and OLLAMA_HOST

LangChain4j's Spring Boot starter exposes an Ollama-compatible API. Any Ollama-native client
(the `ollama` CLI, OpenWebUI in Ollama mode, Continue.dev with the Ollama provider) can point
at the router and receive correctly formatted responses. The alias registry dispatches these
requests identically to OpenAI and Anthropic format requests, because `FormatAdapter` normalises
all three formats before the registry lookup runs.

## A8.1 Determining the correct OLLAMA_HOST value

Verify the Ollama mount path after startup:

```bash
curl http://10.0.1.251:8080/actuator/mappings | grep -i ollama
```

### Outcome 1 — mounted at /ollama (default in most versions)

```bash
export OLLAMA_HOST=http://10.0.1.251:8080/ollama
OLLAMA_HOST=http://10.0.1.251:8080/ollama ollama list
OLLAMA_HOST=http://10.0.1.251:8080/ollama ollama run llama3.2:8b
```

### Outcome 2 — mounted at root /

```bash
export OLLAMA_HOST=http://10.0.1.251:8080
```

To force a specific path in `application.properties`:

```properties
langchain4j.ollama.serving.base-path=/ollama
```

## A8.2 Client configuration reference

### ollama CLI

```bash
export OLLAMA_HOST=http://10.0.1.251:8080/ollama
ollama list                        # should return registry model names
ollama run qwen2.5-coder:32b       # routes to 2018 Mini via registry
ollama run llama3:70b              # routes to Mac Pro via registry
```

### OpenWebUI

In Settings → Connections → Ollama API, set the Ollama Base URL:
`http://10.0.1.251:8080/ollama`

OpenWebUI calls `/ollama/api/tags` to populate the model dropdown. Because the router returns
all registry keys from that endpoint, all cluster models appear as selectable options.

### Continue.dev (Ollama provider)

```json
{
  "models": [{
    "title": "Private Cluster (Ollama)",
    "provider": "ollama",
    "model": "qwen2.5-coder:32b",
    "apiBase": "http://10.0.1.251:8080/ollama"
  }]
}
```

## A8.3 The /ollama/api/tags endpoint

Clients call this to enumerate available models. The router returns registry keys formatted as
Ollama model entries. `size` is set to 0 (informational only — does not affect routing).

## A8.4 How Ollama-format dispatch works end to end

1. Client calls `POST /ollama/api/chat` with `{"model": "qwen2.5-coder:32b", ...}`
2. `FormatAdapter` normalises to internal prompt string
3. `RouterController.dispatch()` checks `modelAliasRegistry.get("qwen2.5-coder:32b")` → `"code"`
4. Registry hit — `routeByCategory("code", sid, prompt)` dispatches to `CoderAgent`
5. `CoderAgent` calls `qwen2.5-coder:32b` on 2018 Mini (:11434)
6. Response translated back to Ollama wire format
7. Client receives Ollama-format response

If the model name is not in the registry, step 4 falls through to the classifier as normal.

## A8.5 Updated implementation order

Append to the implementation order from Section A7:

1. Verify Ollama mount path via `/actuator/mappings`
2. Confirm `GET /ollama/api/tags` returns registry keys
3. Verify with: `OLLAMA_HOST=http://10.0.1.251:8080/ollama ollama list`
4. Configure OpenWebUI Ollama Base URL and confirm model dropdown populates

---

*End of addendum*
