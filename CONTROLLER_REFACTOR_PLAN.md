# Controller Refactor Plan — Move Protocol Controllers to `mcpserver`

Move `AnthropicController`, `OpenAiController`, and `OllamaController` from
`ai-router` into the `com.lantz:mcpserver` library so any application that depends
on the library can opt in to any or all wire-format endpoints via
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
| `AnthropicController` | `ai-router/controller` | `mcpserver` | ⬜ Pending |
| `OpenAiController` | `ai-router/controller` | `mcpserver` | ⬜ Pending |
| `OllamaController` | `ai-router/controller` | `mcpserver` | ⬜ Pending |
| `AnthropicService` | `ai-router/service` | `mcpserver` | ⬜ Pending |
| `OpenAiService` | `ai-router/service` | `mcpserver` | ⬜ Pending |
| `OllamaService` | `ai-router/service` | `mcpserver` | ⬜ Pending |
| `FormatAdapter` | `ai-router/tools` → abstract class | `mcpserver` | ✅ Abstract, ready to move |
| `RouterFormatAdapter` | `ai-router/tools` → concrete `@Component` | stays in `ai-router` | ✅ Done |
| `SessionIdExtractor` | `ai-router/memory` → concrete class | `mcpserver` → interface; ai-router keeps impl | ⬜ Pending |
| `DispatchService` | `ai-router/service` → concrete `@Service` | `mcpserver` → interface; ai-router keeps impl | 🔲 Design TBD |
| Static prompt-parsing utilities | `ai-router/service/DispatchService` | `mcpserver` → `McpMessageUtils` | ⬜ Pending |

---

## What Has Been Done

### Controllers slimmed to thin delegates
`AnthropicController`, `OpenAiController`, and `OllamaController` each contain only
the Spring `@*Mapping` annotations and a single `return service.handle*(body, req)`
call. All logic has moved to the corresponding service.

### Services extracted
`AnthropicService`, `OpenAiService`, and `OllamaService` in `ai-router/service`
hold all business logic, streaming, and formatting. They depend on `FormatAdapter`,
`SessionIdExtractor`, and `DispatchService`.

### `FormatAdapter` made abstract
`FormatAdapter` is now an abstract class with:
- All wire-format translation logic (format-generic, no cluster specifics)
- `protected abstract String[][] getModelsList()` — extension point for the model catalogue
- `buildModelsList()` delegates to `getModelsList()`
- `protected String serverName` — injected from `mcp.server.name`

`@Component` has been removed; the abstract class is ready to move to `mcpserver`.

### `RouterFormatAdapter` created
`RouterFormatAdapter extends FormatAdapter` is the `@Component` that stays in
`ai-router`. It implements `getModelsList()` with the cluster-specific model entries.
Services inject `FormatAdapter` by type; Spring provides `RouterFormatAdapter`.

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
- Model alias registry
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
- [ ] Override `buildToolArguments` in `McpTools` or `AnthropicService` subclass
- [ ] Update `build.gradle` → `mcpserver:1.4.0`
- [ ] Regression test all three wire formats end-to-end
