# Dependency notes and the protocol library

Reference for the router, moved out of `CLAUDE.md` (Ai-router#46). A section named in quotes
that isn't in this file is found through the table "Reference by topic" in `CLAUDE.md`.

## Key dependency notes

- **Spring Boot `4.2.0`** (Spring Framework 7.1, Tomcat 11 / Servlet 6.1; since 2026-11-21).
  `spring-boot-starter-webmvc` (Boot 4's name for the web starter); `TomcatServletWebServerFactory`
  is `org.springframework.boot.tomcat.servlet` now. Tomcat is pinned to `11.0.29` by
  `build-logic`'s `net.blantz.app-conventions` (Boot 4.2.0 manages 11.0.27).
- **Jackson 2 everywhere in our code, Jackson 3 only inside Boot.** Boot 4 defaults to Jackson 3
  (`tools.jackson.*`); the router, the `net.blantz` libraries (`JsonNode`/`ObjectNode` in
  frontend-protocols' controllers) and LangChain4j are Jackson 2. `spring-boot-jackson2` (in
  `build.gradle`) plus `spring.http.converters.preferred-json-mapper=jackson2` keep Spring MVC's
  converters and the injected `ObjectMapper` bean (`CloudGate`, `GeminiCloudService`) on Jackson 2
  (`build-logic/README.md`, "Spring Boot 4 and Jackson"). Jackson 2 is Boot 4.2.0's managed
  `2.21.8`; never set `jackson-bom.version` (the Jackson 3 BOM in Boot 4).
- **LangChain4j BOM `1.24.1`** — imported in `build.gradle` (`dev.langchain4j:langchain4j-bom`):
  `langchain4j` (AiServices), `langchain4j-ollama` and `langchain4j-embeddings-all-minilm-l6-v2`
  (beta line, `1.24.1-beta34`). Not declared (Ai-router#34): the Spring starter (the agents are
  built in `wiring/AgentBeans`), `langchain4j-qdrant` (unused; the Qdrant client, `1.20.0`, comes
  from rag-common) and `langchain4j-mcp` (mcpclient exports it as `api`, with
  `langchain4j-http-client-jdk`).
- **gRPC `1.84.1`** (Qdrant client): Boot 4.2.0 manages grpc-java; don't force a version (any
  gRPC since 1.73.0 bundles a Netty that uses VarHandles).
- **Logback pinned to `1.6.6`** (`dependencyManagement` in `build.gradle`, Spring Boot 4.2.0's
  version) so no transitive dependency can pair an older logback-classic with a newer logback-core
  (`AbstractMethodError` at startup).
- **SSE**: Spring 7's `SseEmitter` writes `data: ` (with a space) and `event:`; the Gemini stream
  is written straight to the `HttpServletResponse` as `data: {json}` (the Gemini CLI needs the space).
- **Exactly one `HttpClientBuilderFactory` on the classpath, and no `-D` pin.**
  `langchain4j-http-client-jdk` (via `langchain4j-mcp`) is the only implementation. The plain
  `langchain4j-ollama` module is used rather than `langchain4j-ollama-spring-boot-starter`: the
  starter's autoconfig hard-references `langchain4j-http-client-spring-restclient`, which adds a
  second implementation (a `ServiceHelper` "Found 2 implementations" startup warning, plus an
  `IllegalStateException` at build time unless pinned with
  `-Dlangchain4j.http.clientBuilderFactory`). Every `OllamaChatModel`, including `fastModel`, is
  built in `ClusterConfig` / `OllamaModelFactory`. The `langchain4j.ollama.chat-model.*` keys in
  `application.properties` are plain config read by `GenerateImageTool`, not starter
  configuration. Don't re-add the starter (or anything else that pulls in
  `langchain4j-http-client-spring-restclient` / `langchain4j-http-client-spring-boot4-restclient`) without removing the other implementation.
- **`truncate(false)` on every `OllamaChatModel`/`OllamaStreamingChatModel` bean.** Ollama's
  server-side default (`truncate=true`) silently drops the front of an over-long prompt and answers
  from what's left, with a normal `200` and no signal anywhere that content was lost. With
  `truncate(false)` Ollama returns an error instead when a prompt exceeds `numCtx`, so an
  over-budget request fails loudly rather than the coder/critic/RAG pipeline silently reviewing a
  truncated file or dropped context.
- **Explicit tool error handlers on `StrongAgent`** (`ClusterConfig.strongAgent`, the only agent
  with tools). LangChain4j 1.21 logs a `ToolErrorHandlingNotice` warning when they're left at the
  defaults, which are due to change. Bad tool arguments go back to the model so it can retry
  (`sendExceptionMessageToLlm`). A failing tool sends the model a generic "tool failed" message
  (`sendGenericMessageToLlmUnlessVisibleToLlm`) rather than the raw exception text, which can carry
  URLs, paths or downstream responses, so the answer still completes without that tool. To show
  the model a specific message, a tool throws `ToolErrorVisibleToLlm`.
- **Cloud "brainiac" providers** (`GroqService`, `GeminiCloudService`, `AnthropicCloudService`,
  `OpenRouterService`; `groq.*`, `gemini.*`, `anthropic-cloud.*`, `openrouter.*` in
  `application.properties`; chains of them are in "Cloud chains"). Every call goes through
  `CloudGate` and is refused while `cluster.cloud.enabled=false` (the default; see "Cloud gate").
  Each is disabled while its API key is blank, and `cluster.brainiac.provider=local` keeps "brainiac" on StrongAgent (also the code default when the
  property is missing or unrecognised, so a typo never sends brainiac answers to the cloud).
  Models are set there (`groq.verify-model`, `gemini.model`, `anthropic-cloud.model`,
  `openrouter.model`). Groq no longer serves Llama models (2026-12-27); its model here is
  `qwen/qwen3.8-27b`, of another family than the local brainiac. Current
  Gemini and Claude models reason before answering, so `max-tokens` (16000) covers reasoning plus
  the reply and an empty answer is an error, not a blank string. `AnthropicCloudService` reads only
  `text` blocks (a response can start with `thinking` blocks), raises `stop_reason: "refusal"` as
  an error, sends `output_config.effort` (`anthropic-cloud.effort`, default `high`), and opts into
  server-side refusal fallback (`fallbacks: "default"`, beta `server-side-fallback-2026-07-01`; on
  Sonnet 5.5 it retries only `cyber` and `frontier_llm` declines). It still sends
  `anthropic-version: 2023-06-01`; moving to `2026-10-21` is a header change, since it sends no
  sampling parameters or documents.
- **`net.blantz:mcpserver:2.1.2`** — the MCP server library (see `../mcpserver`), on the official
  MCP Java SDK. **`net.blantz:mcpclient:2.0.1-SNAPSHOT`** — the external MCP client (`ExternalMcpRegistry`),
  on `langchain4j-mcp`.
- **`net.blantz:cloud-chat:1.0.1-SNAPSHOT`** — the OpenAI-compatible and Anthropic Messages chat clients
  (see `../cloud-chat`) used by `ProxyService`, `GroqService`, `GeminiCloudService` and
  `AnthropicCloudService`; also used by mealie-helper. History is passed as `ChatTurn`s
  (`provider/ChatTurns.of` maps LangChain4j messages).
- **`net.blantz:app-commons:1.0.0-SNAPSHOT`** — only for `GuardedFetcher` (`fetch_page`, image source
  URLs; Ai-router#42), which brings Apache HttpClient 5 (Boot's managed version).
- **`net.blantz:frontend-protocols:3.3.2-SNAPSHOT`** — the wire-format protocol layer (see
  `../frontend-protocols`). **`net.blantz:rag-common:1.0.1-SNAPSHOT`** — the Qdrant contract shared with
  ingest-watcher. All four libraries come from source when built through `~/git/ai/cluster-build`.
- **Lombok `1.18.48`** (the first release that supports JDK 27) (`compileOnly` + `annotationProcessor`, plus the test-scope equivalents)
  generates simple accessors (e.g. `BackendConfig`, `RerankerConfig`). The root `lombok.config`
  sets `lombok.addLombokGeneratedAnnotation = true`, so every generated member carries
  `@lombok.Generated` and JaCoCo excludes it from coverage.
- **`langchain4j-embeddings-all-minilm-l6-v2`** — bundles an ONNX model (~80 MB). Expected.
- **`OllamaImageModel`** is not used. Image generation calls Ollama's `/api/generate` directly via
  `java.net.http.HttpClient` with `HTTP_1_1` forced (Ollama's HTTP/2 implementation silently drops
  large image responses).
- **Qdrant gRPC port is 6334**, not 6333 (REST). Connecting to 6333 returns HTTP/1.1 text
  and gRPC throws "First received frame was not SETTINGS" (hex `485454502f` = `HTTP/`).

## Protocol package design

`net.blantz:frontend-protocols` contains generic wire-format protocol code with no dependency on
the private cluster and no LLM calls — the one seam is `ChatBackend` (implemented by
`ClusterService`). To change the protocol layer, edit that library and check both with
`cd ~/git/ai/cluster-build && ./check-all.sh frontend-protocols`.
