# Controller Refactor Plan — Move Protocol Controllers to a library

> **STATUS: COMPLETED (with a revised target).** The protocol layer was extracted not into
> `mcpserver` but into a dedicated new library, **`com.lantz:frontend-protocols:1.0.0`**
> (`../frontend-protocols`, package `com.lantz.protocol`). The full layer moved — the Anthropic /
> OpenAI / Ollama / Gemini controllers and services, plus `FormatAdapter`, `ProtocolUtils`,
> `SessionIdExtractor`, and the `DispatchService` / `LocalConfig` seams. The cluster coupling was
> broken by broadening `DispatchService` so the services depend only on the interface
> (`ClusterService` implements it). Ai-router now consumes the library and component-scans
> `com.lantz.protocol`. The historical plan below is retained for context; the chosen home was a
> separate frontend-protocols artifact rather than `mcpserver`.

Move `AnthropicController`, `OpenAiController`, and `OllamaController` from
`ai-router` into a reusable library so any application that depends
on it can opt in to any or all wire-format endpoints via
`@ConditionalOnProperty`, with no boilerplate of their own.

---

## Motivation

The three controllers are generic protocol adapters — they translate Anthropic,
OpenAI, and Ollama wire formats into a common routing call and back. Nothing in them
is specific to the private AI cluster. Any Spring Boot application that wants to expose
those endpoints and delegates to a `RouterDispatch` implementation should be able to
get them for free from the library, the same way `McpController` is provided today.

---

## Scope

| Class | Current location | Target | Status |
|---|---|---|---|
| `AnthropicController` | `com.lantz.protocol.anthropic` | `mcpserver` | ⬜ Pending |
| `OpenAiController` | `com.lantz.protocol.openai` | `mcpserver` | ⬜ Pending |
| `OllamaController` | `com.lantz.protocol.ollama` | `mcpserver` | ⬜ Pending |
| `AnthropicService` | `com.lantz.protocol.anthropic` | `mcpserver` | ⬜ Pending |
| `OpenAiService` | `com.lantz.protocol.openai` | `mcpserver` | ⬜ Pending |
| `OllamaService` | `com.lantz.protocol.ollama` | `mcpserver` | ⬜ Pending |
| `FormatAdapter` | `com.lantz.protocol.utils` | `mcpserver` | ✅ In protocol layer, ready to move |
| `SessionIdExtractor` | `com.lantz.protocol.utils` | `mcpserver` → interface; ai-router keeps impl | ⬜ Pending |
| `DispatchService` | `com.lantz.protocol.interfaces` | `mcpserver` → interface already; ai-router provides impl | ✅ Interface done |
| `LocalConfig` | `com.lantz.protocol.interfaces` | `mcpserver` → interface already | ✅ Interface done |
| `ProtocolUtils` | `com.lantz.protocol.utils` | `mcpserver` | ⬜ Pending |
| Static prompt-parsing utilities | `com.lantz.protocol.anthropic.AnthropicUtils` | `mcpserver` → `McpMessageUtils` | ⬜ Pending |

---

## What Has Been Done

### `com.lantz.protocol` package created in ai-router
All generic protocol code has been moved from `com.lantz.airouter.{service,tools,controller,memory}`
into a new top-level `com.lantz.protocol` package with the following subpackages:

- `com.lantz.protocol.anthropic` — `AnthropicController`, `AnthropicService`, `AnthropicUtils`
- `com.lantz.protocol.ollama` — `OllamaController`, `OllamaService`
- `com.lantz.protocol.openai` — `OpenAiController`, `OpenAiService`
- `com.lantz.protocol.interfaces` — `DispatchService` (interface), `LocalConfig` (interface)
- `com.lantz.protocol.utils` — `FormatAdapter`, `ProtocolUtils`, `SessionIdExtractor`

### `@ConditionalOnMissingClass` annotations added
Every class and interface in `com.lantz.protocol.*` has been annotated with
`@ConditionalOnMissingClass` referencing its own fully-qualified name. This is a no-op
today — the class is always on the classpath — but prepares for the library move: once
the class is inside `com.lantz:mcpserver`, consuming applications can override any individual
class by providing their own implementation, and the library version will back off.

### Controllers slimmed to thin delegates
`AnthropicController`, `OpenAiController`, and `OllamaController` each contain only
the Spring `@*Mapping` annotations and a single `return service.handle*(body, req)`
call. All logic has moved to the corresponding service.

### Services extracted
`AnthropicService`, `OpenAiService`, and `OllamaService` in `com.lantz.protocol.*`
hold all business logic, streaming, and formatting. They depend on `FormatAdapter`,
`SessionIdExtractor`, and `DispatchService`.

### `DispatchService` and `LocalConfig` converted to interfaces
`DispatchService` and `LocalConfig` are now interfaces in `com.lantz.protocol.interfaces`.
`ClusterService` in `com.lantz.airouter.service` implements `DispatchService`;
`ClusterConfig` implements `LocalConfig`.

### `ProtocolUtils` created (formerly `OllamaUtils`)
`OllamaUtils` was renamed `ProtocolUtils` and moved to `com.lantz.protocol.utils`. It
received `buildToolArguments` and `extractTextFromToolResult` from `AnthropicUtils` —
both methods are used by Ollama and OpenAI services so belong in the shared utility layer.

### `McpTools` renamed `ClusterMcpTools`
`McpTools` in `com.lantz.airouter.tools` is now `ClusterMcpTools`. All internal
references (class name, constructor, logger, method references) have been updated.

---

## New Interfaces Required in `mcpserver`

### 1. `RouterDispatch`

Replaces `DispatchService` as seen by the services and controllers.

```java
package com.lantz.mcp;

import java.io.IOException;
import java.util.Map;

public interface RouterDispatch {
    String dispatch(String prompt, String modelHint, String sessionId);
    String resolveSpecialistCategory(String modelHint);
    String routeByCategory(String category, String sessionId, String prompt);
    int    ollamaStream(String prompt, ChunkHandler handler) throws Exception;
    long   getSseTimeoutMs();
    String getFastModelName();
    Map<String, String> getModelAliasRegistry();
    McpToolProvider getMcpTools();

    @FunctionalInterface
    interface ChunkHandler {
        void handle(String text, boolean done) throws IOException;
    }
}
```

**Used by each service:**

| Method | AnthropicService | OpenAiService | OllamaService |
|---|---|---|---|
| `dispatch()` | ✓ | ✓ | ✓ |
| `resolveSpecialistCategory()` | ✓ | ✓ | |
| `routeByCategory()` | ✓ | ✓ | |
| `ollamaStream()` | ✓ | ✓ | |
| `getSseTimeoutMs()` | ✓ | ✓ | |
| `getFastModelName()` | ✓ | ✓ | |
| `getModelAliasRegistry()` | | | ✓ |
| `getMcpTools()` | ✓ | | |

### 2. `SessionResolver`

Replaces `SessionIdExtractor`. Produces a stable per-session string key.

```java
package com.lantz.mcp;

import jakarta.servlet.http.HttpServletRequest;

public interface SessionResolver {
    String extract(HttpServletRequest req, String conversationId, String apiKey);
}
```

`SessionIdExtractor` in ai-router implements this interface. All services inject
`SessionResolver`; Spring provides the ai-router implementation.

### 3. `McpMessageUtils` (utility class, not an interface)

Static helpers currently on `DispatchService` move here. All are protocol-generic
and have no dependency on ai-router internals.

```java
package com.lantz.mcp;

public final class McpMessageUtils {
    public static String stripSystemReminders(String prompt) { ... }
    public static String extractToolResultText(JsonNode body) { ... }
    public static String extractSlashCommandTool(String rawPrompt) { ... }
    public static String extractSlashCommandArgs(String rawPrompt) { ... }
    public static String extractInlineSlashCommandArgs(String rawPrompt) { ... }
}
```

### 4. `buildToolArguments` — Partial Move

`AnthropicService.buildToolArguments` has two layers:

- **Generic layer**: looks up the first parameter name from `provider.toolDefinitions()`.
  → Becomes a default method on `McpToolProvider` in `mcpserver`.
- **Cluster-specific layer**: `switch` cases for `generate_image`, `deep_code_review`, etc.
  → Stays in ai-router; `AnthropicService` (or `McpTools`) overrides the default.

---

## `@ConditionalOnProperty` Gates

| Controller / Service | Property | Default |
|---|---|---|
| `AnthropicController` + `AnthropicService` | `mcp.controllers.anthropic.enabled` | `true` |
| `OpenAiController` + `OpenAiService` | `mcp.controllers.openai.enabled` | `true` |
| `OllamaController` + `OllamaService` | `mcp.controllers.ollama.enabled` | `true` |

---

## Auto-Configuration

Controllers and services are registered via Spring Boot auto-configuration.
Add to `mcpserver`'s `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`:

```
com.lantz.mcp.McpAutoConfiguration          # already exists
com.lantz.mcp.AnthropicAutoConfiguration    # new
com.lantz.mcp.OpenAiAutoConfiguration       # new
com.lantz.mcp.OllamaAutoConfiguration       # new
```

Each `*AutoConfiguration` is `@ConditionalOnProperty` gated and
`@ConditionalOnBean(RouterDispatch.class)` — if the consuming application does not
provide a `RouterDispatch` bean the controller/service pair is silently skipped.

---

## Changes Required in `ai-router` (when move is executed)

1. `DispatchService` implements `RouterDispatch`
2. `SessionIdExtractor` implements `SessionResolver`
3. Services and controllers update their injection types:
   - `DispatchService` → `RouterDispatch`
   - `SessionIdExtractor` → `SessionResolver`
4. Delete `AnthropicController`, `OpenAiController`, `OllamaController` (replaced by library)
5. Delete `AnthropicService`, `OpenAiService`, `OllamaService` (replaced by library)
6. `RouterFormatAdapter` stays — it is the cluster-specific impl of the abstract `FormatAdapter`
7. Add `application.properties` entries if any controller should be disabled
8. Bump `mcpserver` dependency to `1.4.0`

---

## Remaining Design Question: `DispatchService`

`DispatchService` is the largest dependency. It currently holds:
- Agent routing (PlannerAgent, CoderAgent, Critic1Agent, Critic2Agent, RagAgent, FastAgent)
- Direct Ollama streaming (`ollamaStream`)
- Reference to `McpToolProvider` (`.mcpTools`)
- SSE timeout configuration
- All static prompt-parsing utilities (to move to `McpMessageUtils`)

The `RouterDispatch` interface (above) captures everything the services need.
`DispatchService` in ai-router implements it. No instance of `DispatchService` moves
to `mcpserver` — only the interface does.

**Open question:** should `ollamaStream` and the static utilities be factored out of
`DispatchService` into a separate class before the move, or is keeping them on the
concrete `DispatchService` implementation acceptable? The interface boundary hides
the implementation detail either way.

---

## Migration Checklist

### `mcpserver` changes
- [ ] Bump to `1.4.0`
- [ ] Add `RouterDispatch` interface
- [ ] Add `SessionResolver` interface
- [ ] Add `McpMessageUtils` utility class
- [ ] Add `buildToolArguments` default method to `McpToolProvider`
- [ ] Move `FormatAdapter` (abstract class, already prepared)
- [ ] Move `AnthropicService` → update imports, inject `RouterDispatch` + `SessionResolver`
- [ ] Move `OpenAiService` → same
- [ ] Move `OllamaService` → same
- [ ] Move `AnthropicController` → add `@ConditionalOnProperty`
- [ ] Move `OpenAiController` → add `@ConditionalOnProperty`
- [ ] Move `OllamaController` → add `@ConditionalOnProperty`
- [ ] Write `AnthropicAutoConfiguration`, `OpenAiAutoConfiguration`, `OllamaAutoConfiguration`
- [ ] Update `AutoConfiguration.imports`
- [ ] Write tests for new interfaces and moved classes

### `ai-router` changes
- [ ] `DispatchService` implements `RouterDispatch`
- [ ] `SessionIdExtractor` implements `SessionResolver`
- [ ] Delete three controllers (replaced by library)
- [ ] Delete three services (replaced by library)
- [ ] Override `buildToolArguments` in `ClusterMcpTools` or `AnthropicService` subclass
- [ ] Update `build.gradle` → `mcpserver:1.4.0`
- [ ] Regression test all three wire formats end-to-end
