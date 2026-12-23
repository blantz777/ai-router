# PRIVATE AI CLUSTER
## LangChain4j Router — Design & Implementation Guide

*v8 — adds explicit wiringMode wiring; see change notes at the end of this document*

---

# 1. What is LangChain4j

LangChain4j is an open-source Java library for building LLM-powered applications on the JVM.
It is the Java equivalent of the widely-used Python LangChain framework, and provides a unified
API that abstracts over multiple LLM providers and vector stores — so code does not need to
change when switching between them.

The library integrates natively with Spring Boot via an official starter, which auto-configures
AI service beans, chat models, embedding models, and vector store connections from
`application.properties`. This means most of the wiring is declarative rather than imperative.

## 1.1 Core capabilities

- **Unified LLM API** — one consistent interface covering 15+ providers (Ollama, OpenAI,
  Anthropic, Gemini, Bedrock, and others). Switching providers is a configuration change, not a
  code change.
- **AI Services** — a declarative, annotation-driven abstraction (`@AiService`) that turns a
  Java interface into a fully wired AI agent. LangChain4j generates the implementation at
  runtime and registers it as a Spring bean.
- **Chat Memory** — built-in conversation history management. Supports message-window memory
  (keep last N messages) and token-window memory (keep last N tokens). Can be persisted to a
  database between requests.
- **RAG pipeline** — a complete document ingestion and retrieval pipeline. Ingest from files,
  URLs, S3, GitHub. Split, embed, and store in a vector store. Retrieve with query
  transformation, re-ranking, and routing.
- **Tool / Function Calling** — methods annotated with `@Tool` are automatically exposed to the
  LLM as callable functions. The model decides when to call them; LangChain4j handles the
  execution loop.
- **MCP support** — Model Context Protocol integration, allowing the router to expose tools to
  MCP-compatible clients such as Claude Code.
- **Streaming** — real-time token-by-token response streaming via reactive streams.
- **Guardrails** — input and output validation hooks on AI Services, for enforcing safety checks
  or output format constraints.
- **Output Parsers** — automatic mapping of model text responses to typed Java objects or enums.

## 1.2 What requires code vs. configuration

The Spring Boot starter handles a significant amount automatically from `application.properties`:
model connections, embedding model wiring, and vector store connections are all auto-configured.
The parts that require Java code are:

- The `@AiService` interface definitions — one interface per agent, declaring what the agent
  does and which model it uses.
- The routing controller — an HTTP controller that receives incoming requests, classifies them,
  and dispatches to the correct agent.
- Any `@Tool` methods the agents can call — for example, a web search tool or a code execution
  tool.
- Custom `ClusterConfig` beans — because each node in this cluster uses a different model and
  endpoint, a small configuration class wires up the non-default `OllamaChatModel` beans.

Everything else — model timeouts, Qdrant connection details, embedding model selection, server
port — is `application.properties`.

---

# 2. How We Are Using LangChain4j

The Spring Boot application on the M4 Mini (`10.0.1.251:8080`) is the single entry point for
all AI clients in the cluster. It exposes three API formats so that any client can connect
without modification:

- **OpenAI format** — `POST /v1/chat/completions` (used by Continue.dev, custom React/RN apps,
  and most third-party tools)
- **Anthropic format** — `POST /v1/messages` (used by Claude Code)
- **Ollama format** — `POST /ollama/api/chat` (used by OpenWebUI)
- **MCP tools** — `POST /mcp` (JSON-RPC 2.0; used by Claude Code tool calls)

When a request arrives, the router inspects the prompt and request metadata, selects the most
appropriate agent, and forwards the work to the correct cluster node. The response is then
translated back to the format the client expects.

## 2.1 The agents

> **Note (current cluster):** The original five-agent split below has since changed. The critics
> now both run **qwen2.5:7b on the M4 Mini** (the Intel Minis were retired), the Coder runs
> **qwen2.5-coder:7b**, and a **StrongAgent** was added for complex general prompts. See
> `MODEL_ROUTING.md` and the `backends[*]` block in `application.properties` for the authoritative,
> live model/node assignments. The table below reflects the current state.

| Agent    | Model                           | Node           | Endpoint                               | Used for |
|----------|---------------------------------|----------------|----------------------------------------|----------|
| Planner  | llama3:70b                      | Mac Pro        | 10.0.1.250:11434                       | Reasoning, task decomposition, complex queries |
| Coder    | qwen2.5-coder:7b                | 2018 Mac Mini  | 10.0.1.248:11434                       | Code generation, refactoring, code review |
| Critic 1 | qwen2.5:7b                      | M4 Mini        | 10.0.1.251:11434                       | Correctness, bugs, edge cases |
| Critic 2 | qwen2.5:7b                      | M4 Mini        | 10.0.1.251:11434                       | Code quality, design patterns, security |
| Strong   | qwen2.5:7b *(temp; → qwen3:32b)*| M4 Mini        | 10.0.1.251:11434                       | Complex analysis, deep reasoning, comparisons |
| RAG/Fast | qwen2.5:7b + Qdrant             | M4 Mini (Ollama) | 10.0.1.251:11434 + 10.0.0.254:6334  | Document Q&A and simple/fast queries |

## 2.2 Routing logic

The router uses a lightweight classification step (only for the `auto` model hint and the
FastAgent fallback path) to select the agent. Classification is **not** an LLM call — it is the
zero-latency heuristic `PromptClassifier` (keyword/length matching). The categories map directly
to agents:

- `code` / programming / debug / refactor → Coder agent
- `plan` / design / architecture / multi-step → Planner agent
- `review` / critique / check / verify → Critic 1 + Critic 2 (parallel)
- `rag` / document / search / "what does" / "according to" → RAG agent
- `strong` / complex analysis / comparison / long prompts → Strong agent
- everything else → Fast agent (default)

The classifier adds negligible latency (no model round-trip). For paths where the client
specifies a model explicitly (e.g. `ANTHROPIC_MODEL=llama3:70b`) or a short alias
(`coder`, `planner`, …), the router bypasses classification and routes directly. See
`MODEL_ROUTING.md` for the full dispatch pipeline and classifier rules.

## 2.3 Multi-agent pipeline (Planner + Coder + Critic)

For complex coding tasks, the router can chain three agents in sequence rather than routing to
just one:

1. **Planner** agent breaks the task into subtasks and produces a structured plan.
2. **Coder** agent implements each subtask according to the plan.
3. **Critic 1** (mistral:7b) and **Critic 2** (deepseek-coder:6.7b) review the generated code
   in parallel. Critic 1 focuses on correctness, bugs, and edge cases. Critic 2 focuses on code
   quality, design patterns, and security. Results are merged before returning to the client.

This pipeline is triggered explicitly by the client using the MCP tool `generate_with_plan`, or
automatically when the router detects a prompt that scores high on complexity. The two parallel
Critic calls are executed via `CompletableFuture` and their feedback concatenated in the
response.

---

# 3. Project Structure

The project is a standard Spring Boot 3.5.3 application. The source tree splits into two
top-level packages:

**`net.blantz.airouter`** — cluster-specific code:

| Package / File | Responsibility |
|---|---|
| `config/ClusterConfig.java` | `OllamaChatModel` beans per cluster node; QdrantClient; RAG content retrievers |
| `agents/PlannerAgent.java` | `@AiService` — llama3:70b on Mac Pro; plannerRetriever |
| `agents/CoderAgent.java` | `@AiService` — qwen2.5-coder:7b on 2018 Mini; coderRetriever |
| `agents/Critic1Agent.java` | `@AiService` — qwen2.5:7b on M4 Mini (10.0.1.251) |
| `agents/Critic2Agent.java` | `@AiService` — qwen2.5:7b on M4 Mini (10.0.1.251). Critics called in parallel via `CompletableFuture`. |
| `agents/RagAgent.java` | `@AiService` with `ContentRetriever` — retrieves from Qdrant, generates with qwen2.5:7b |
| `agents/FastAgent.java` | `@AiService` — qwen2.5:7b on M4 Mini native Ollama (:11434). General chat and default path. |
| `agents/StrongAgent.java` | `@AiService` — qwen2.5:7b (temp; → qwen3:32b) on M4 Mini. Complex analysis / reasoning path. |
| `classifier/PromptClassifier.java` | Heuristic keyword/length prompt classifier (no LLM call) |
| `memory/ChatMemoryConfig.java` | `ChatMemoryProvider` beans per agent — see Section 6 |
| `memory/SessionMemoryStore.java` | `ConcurrentHashMap`-backed `ChatMemoryStore` with 30-min idle eviction |
| `service/ClusterService.java` | Implements `DispatchService`; routes prompts to agents by model name or classifier category |
| `config/ClusterConfig.java` | Implements `LocalConfig`; also surfaces external MCP tools via the autowired `ExternalMcpRegistry` |
| `utils/ClusterMcpTools.java` | Implements `McpToolProvider`; combines internal + external tools; used by `McpController` |
| `tools/*.java` | Internal tool implementations — `GenerateImageTool`, `DeepCodeReviewTool`, `ReviewFileTool`, `ReviewDirectoryTool`, `GenerateWithPlanTool`, `WebSearchTool` (each one a `@Component`) |
| `controller/DashboardStatusController.java` | `GET /api/status` — probes all cluster endpoints in parallel |
| `controller/ImageController.java` | `GET /images/{filename}` — serves generated images |
| `warmup/ModelWarmupService.java` | Fires on startup; pre-loads all models; sets `keep_alive=-1` |

**`net.blantz.protocol`** — generic protocol layer, now extracted into the
**`net.blantz:frontend-protocols:1.0.0`** library (`../frontend-protocols`; package name unchanged).
Ai-router pulls it in as a dependency and component-scans it
(`scanBasePackages = {"net.blantz.airouter", "net.blantz.protocol"}`); `ClusterService` implements the
`DispatchService` seam and `ClusterConfig` implements `LocalConfig`. The classes below live in that
library, **not** in Ai-router:

| Package / File | Responsibility |
|---|---|
| `interfaces/DispatchService.java` | Interface: route prompt → response (impl: `ClusterService`) |
| `interfaces/LocalConfig.java` | Interface: deployment-specific config — model catalogue, prompt messages (impl: `ClusterConfig`) |
| `utils/FormatAdapter.java` | Anthropic ↔ OpenAI ↔ Ollama ↔ Gemini wire-format translation |
| `utils/ProtocolUtils.java` | Ollama streaming + MCP tool argument/result helpers |
| `utils/SessionIdExtractor.java` | Per-client session ID strategy — see Section 6.2 |
| `SharedController.java` | `GET /v1/models` (format chosen by request header) |
| `anthropic/AnthropicController.java` | `POST /v1/messages`, `POST /v1/messages/count_tokens` |
| `anthropic/AnthropicService.java` | Anthropic SSE logic, `tool_use` detection and deduplication |
| `anthropic/AnthropicUtils.java` | Prompt sanitisation, slash-command parsing |
| `ollama/OllamaController.java` | `POST /ollama/api/chat`, `POST /api/chat`, `GET /ollama/api/tags`, etc. |
| `ollama/OllamaService.java` | Ollama NDJSON streaming logic, MCP tool keyword detection |
| `openai/OpenAiController.java` | `POST /v1/chat/completions` |
| `openai/OpenAiService.java` | OpenAI SSE logic |
| `gemini/GeminiController.java`, `GeminiService.java`, `GeminiAdapter.java` | Gemini CLI inbound surface — see `Gemini_Inbound_Design.md` |

The **MCP client** layer (`ExternalMcpRegistry`, `McpClientSupport`) was likewise extracted, into
the **`net.blantz:mcpclient`** library (`../mcpclient`); Ai-router reaches it through the
`LocalConfig` seam (`ClusterConfig` autowires `ExternalMcpRegistry`). See
`External_MCP_Integration.md`.

`resources/static/index.html` — cluster dashboard served at `/`.

---

# 4. Configuration

## 4.1 build.gradle

Use LangChain4j BOM **`1.0.0-beta1`** to keep all LangChain4j dependency versions in sync.
Do not specify individual version numbers for LangChain4j artifacts.

> **Note:** The design originally listed BOM version `1.13.1`, which does not exist. The
> correct current version is `1.0.0-beta1`. The `1.x` series is still in beta.

```groovy
plugins {
    id 'org.springframework.boot' version '3.5.3'
    id 'io.spring.dependency-management' version '1.1.7'
    id 'java'
}

group = 'net.blantz'
version = '0.0.1-SNAPSHOT'
java.sourceCompatibility = JavaVersion.VERSION_21

repositories { mavenCentral() }

dependencyManagement {
    imports {
        mavenBom "dev.langchain4j:langchain4j-bom:1.0.0-beta1"
    }
}

dependencies {
    implementation 'org.springframework.boot:spring-boot-starter-web'
    implementation 'org.springframework.boot:spring-boot-starter-actuator'
    implementation 'dev.langchain4j:langchain4j-spring-boot-starter'
    implementation 'dev.langchain4j:langchain4j-ollama-spring-boot-starter'   // ← see note below
    implementation 'dev.langchain4j:langchain4j-embeddings-all-minilm-l6-v2'
    implementation 'dev.langchain4j:langchain4j-qdrant'
    implementation 'com.fasterxml.jackson.core:jackson-databind'
    testImplementation 'org.springframework.boot:spring-boot-starter-test'
}

tasks.named('test') { useJUnitPlatform() }
```

> **Dependency note:** The original design listed `langchain4j-ollama`. The correct artifact
> for Spring Boot auto-configuration is `langchain4j-ollama-spring-boot-starter`. The bare
> `langchain4j-ollama` library omits the auto-configuration hooks needed to wire the default
> `OllamaChatModel` bean from `application.properties`.

## 4.2 application.properties

```properties
server.port=8080

# ── Fast agent / default model (M4 Mini — Exo :52415) ──────────────────────
langchain4j.ollama.chat-model.base-url=http://10.0.1.251:11434
langchain4j.ollama.chat-model.model-name=qwen2.5:7b
langchain4j.ollama.chat-model.timeout=60s

# ── Cluster node URLs ────────────────────────────────────────────────────────
cluster.macpro.url=http://10.0.1.250:11434
cluster.macpro.model=llama3:70b
cluster.macpro.timeout=180s

cluster.mini1.url=http://10.0.1.252:11434
cluster.mini1.model=mistral:7b
cluster.mini1.timeout=60s

cluster.mini2.url=http://10.0.1.253:11434
cluster.mini2.model=deepseek-coder:6.7b
cluster.mini2.timeout=60s

cluster.mini3.url=http://10.0.1.248:11434
cluster.mini3.model=qwen2.5-coder:32b
cluster.mini3.timeout=120s

# ── Qdrant ───────────────────────────────────────────────────────────────────
qdrant.host=10.0.0.254
qdrant.port=6334
qdrant.collection=documents

# ── Chat Memory ───────────────────────────────────────────────────────────────
memory.token-limit.default=4096
memory.token-limit.planner=6144
memory.token-limit.coder=6144
memory.session-timeout-minutes=30
```

---

# 5. Key Class Outlines

## 5.1 ClusterConfig

A `@Configuration` class. Reads the `cluster.*` properties and constructs one `OllamaChatModel`
bean per node. Each bean is named so it can be injected by name into the corresponding
`@AiService`.

```java
@Configuration
public class ClusterConfig {
    @Bean OllamaChatModel plannerModel(...)  // Mac Pro 10.0.1.250:11434, llama3:70b, 180s
    @Bean OllamaChatModel coderModel(...)    // 2018 Mini 10.0.1.248:11434, qwen2.5-coder:32b, 120s
    @Bean OllamaChatModel critic1Model(...)  // Mini #1 10.0.1.252:11434, mistral:7b, 60s
    @Bean OllamaChatModel critic2Model(...)  // Mini #2 10.0.1.253:11434, deepseek-coder:6.7b, 60s
    @Bean OllamaChatModel fastModel(...)     // M4 Mini Exo 10.0.1.251:52415, llama3.2:8b, 60s
    @Bean ContentRetriever contentRetriever(...) // Qdrant + AllMiniLmL6V2EmbeddingModel
}
```

> **Why `fastModel` is an explicit bean:** With five `OllamaChatModel` beans in the Spring
> context, `AUTOMATIC` wiring cannot determine which model to inject into which `@AiService`.
> `fastModel` makes the Fast and RAG agents' model reference stable and unambiguous. Its URL and
> model name are read from the `langchain4j.ollama.chat-model.*` properties, so there is no
> duplication in `application.properties`.

## 5.2 Agent interfaces

Each agent is a Java interface annotated with `@AiService`. All six interfaces use
`wiringMode = EXPLICIT` so that LangChain4j knows exactly which Spring bean to inject for the
chat model, memory provider, and (for `RagAgent`) content retriever. Without `EXPLICIT`, the
presence of five `OllamaChatModel` beans in the context causes an ambiguity failure at startup.

All agent methods include a `@MemoryId` parameter for session-scoped conversation history.

```java
@AiService(
    wiringMode = AiServiceWiringMode.EXPLICIT,
    chatModel = "plannerModel",
    chatMemoryProvider = "plannerMemoryProvider"
)
@SystemMessage("You are a senior software architect. Break the task into a numbered plan...")
public interface PlannerAgent {
    String plan(@MemoryId String sessionId, @UserMessage String task);
}

@AiService(
    wiringMode = AiServiceWiringMode.EXPLICIT,
    chatModel = "coderModel",
    chatMemoryProvider = "coderMemoryProvider"
)
@SystemMessage("You are an expert Java developer. Write clean, well-commented code.")
public interface CoderAgent {
    String code(@MemoryId String sessionId, @UserMessage String specification);
}

@AiService(
    wiringMode = AiServiceWiringMode.EXPLICIT,
    chatModel = "critic1Model",
    chatMemoryProvider = "critic1MemoryProvider"
)
@SystemMessage("You are a code reviewer. Identify bugs, edge cases, and improvements.")
public interface Critic1Agent {
    String review(@MemoryId String sessionId, @UserMessage String code);
}

@AiService(
    wiringMode = AiServiceWiringMode.EXPLICIT,
    chatModel = "critic2Model",
    chatMemoryProvider = "critic2MemoryProvider"
)
@SystemMessage("You are a senior code reviewer focused on design quality, patterns, and security.")
public interface Critic2Agent {
    String review(@MemoryId String sessionId, @UserMessage String code);
}

// RagAgent names all three beans it needs: model, memory, and retriever
@AiService(
    wiringMode = AiServiceWiringMode.EXPLICIT,
    chatModel = "fastModel",
    chatMemoryProvider = "ragMemoryProvider",
    contentRetriever = "contentRetriever"
)
@SystemMessage("Answer only using the provided documents. Cite your sources.")
public interface RagAgent {
    String answer(@MemoryId String sessionId, @UserMessage String question);
}

@AiService(
    wiringMode = AiServiceWiringMode.EXPLICIT,
    chatModel = "fastModel",
    chatMemoryProvider = "fastMemoryProvider"
)
public interface FastAgent {
    String chat(@MemoryId String sessionId, @UserMessage String prompt);

    // @UserMessage template on the method; parameter uses @V (not @UserMessage) to bind
    // the {{prompt}} placeholder without conflicting with the method-level annotation.
    @UserMessage("Classify the following prompt into one of: code, plan, review, rag, fast.\n\nPrompt: {{prompt}}\n\nReply with one word only.")
    String classify(@V("prompt") String prompt);
}
```

> **`wiringMode = EXPLICIT` is required whenever there are multiple beans of the same type.**
> With five `OllamaChatModel` beans (plannerModel, coderModel, critic1Model, critic2Model,
> fastModel), `AUTOMATIC` mode cannot pick one. All six interfaces must use `EXPLICIT` and name
> every bean they need. Missing any one of the three attributes (`chatModel`,
> `chatMemoryProvider`, `contentRetriever`) will cause an `IllegalConfigurationException` at
> startup rather than a silent wiring error.

> **`@V` vs `@UserMessage` on parameters:** When a method already has a `@UserMessage` template
> annotation, variables in the template are bound using `@V("name")` on the corresponding
> parameter. Using `@UserMessage` on both the method and a parameter is a conflict that
> LangChain4j rejects at startup.

## 5.3 RouterController

A `@RestController` that handles all three API formats. The core dispatch method:

- Extracts the model hint from the request (if present) and short-circuits routing if it matches
  a known model name or category keyword.
- Otherwise calls `fastAgent.classify(prompt)` to determine the category.
- Delegates to the selected agent, then wraps the response in the correct format via
  `FormatAdapter`. For `review` routing, both `Critic1Agent` and `Critic2Agent` are called in
  parallel and their results merged.

The controller also has a `/v1/models` endpoint that returns the cluster node list, so clients
can enumerate available models.

## 5.4 McpController

Exposes two MCP tools:

- **`deep_code_review`** — takes source code as input, sends it to `CoderAgent` for improvement
  suggestions, then pipes the result to `Critic1Agent` and `Critic2Agent` in parallel for a
  final review pass. Returns a structured report with both reviews.
- **`generate_with_plan`** — takes a feature description, runs it through `PlannerAgent` to
  produce a plan, then `CoderAgent` to implement it, then both Critics in parallel to review.
  Returns plan + code + both reviews as a combined response.

---

# 6. Chat Memory

Chat Memory gives agents the ability to retain conversation history across multiple turns within
a session. LangChain4j's `ChatMemory` abstraction handles history management automatically once
a memory bean is injected into an `@AiService`. The router assigns each client connection a
session ID, and LangChain4j maintains a separate memory window per session ID. Sessions expire
after a configurable idle timeout.

## 6.1 Memory strategy

Two strategies are available. Token-window memory is the right choice for this cluster because
code responses are long and a fixed message count would either truncate important context or
allow the window to grow too large for the model.

### TokenWindowChatMemory

Keeps conversation history up to a maximum token count. Older messages are evicted oldest-first
when the limit is reached. The token count is estimated using a simple approximation
(1 token ≈ 4 characters), which is conservative enough to stay within the model's context window
while avoiding the complexity of a per-model BPE tokenizer.

### MessageWindowChatMemory

Keeps the last N messages regardless of token length. Simpler to reason about but unsuitable
when individual messages contain large code blocks. Used only for the Fast agent.

## 6.2 Session ID strategy per client

| Client       | Strategy |
|---|---|
| OpenWebUI    | `body.getId()` — the `id` field in the OpenAI request body |
| Claude Code  | `SHA-256(apiKey + hourBucket)` — ties memory to the instance for one working session |
| React app    | `X-Session-Id` custom request header |
| Continue.dev | `null` — client sends full history inline; no server-side memory |

## 6.3 Memory configuration per agent

| Agent    | Memory type          | Max tokens | Notes |
|----------|----------------------|------------|-------|
| Planner  | TokenWindow          | 6144       | Multi-step design sessions |
| Coder    | TokenWindow          | 6144       | Iterative code refinement |
| Critic 1 | TokenWindow          | 4096       | Review context across turns |
| Critic 2 | TokenWindow          | 4096       | Review context across turns |
| RAG      | TokenWindow          | 4096       | Avoids re-asking same questions |
| Fast     | MessageWindow(6)     | —          | Short Q&A, no long context needed |

## 6.4 New classes

### memory/ChatMemoryConfig.java

A `@Configuration` class that defines one `ChatMemoryProvider` bean per agent type using the
token limits from `application.properties`. Uses `TokenWindowChatMemory` for all agents except
Fast, which uses `MessageWindowChatMemory`.

The `Tokenizer` passed to `TokenWindowChatMemory` is an inline `SimpleTokenizer` that
approximates token count as `text.length() / 4`. The LangChain4j `Tokenizer` interface requires
five abstract methods:

- `estimateTokenCountInText(String)`
- `estimateTokenCountInMessage(ChatMessage)`
- `estimateTokenCountInMessages(Iterable<ChatMessage>)`
- `estimateTokenCountInToolSpecifications(Iterable<ToolSpecification>)`
- `estimateTokenCountInToolExecutionRequests(Iterable<ToolExecutionRequest>)`

All are implemented; the tool-related methods return a rough estimate based on the argument
string lengths.

### memory/SessionMemoryStore.java

Implements `ChatMemoryStore` to provide per-session isolation. Stores message history in a
`ConcurrentHashMap` keyed by session ID. A daemon `ScheduledExecutorService` evicts sessions
idle for longer than `memory.session-timeout-minutes`. For production use this can be backed by
Redis, but in-memory is appropriate for a private LAN cluster.

### memory/SessionIdExtractor.java

A `@Component` called by `RouterController` before dispatching to an agent. Inspects the
incoming request and applies the per-client session ID strategy from Section 6.2. Returns a
`String` session ID passed to the `@AiService` via the `@MemoryId` annotation.

## 6.5 Agent interface changes

Each `@AiService` interface has a `@MemoryId String sessionId` as the first parameter on its
method. LangChain4j uses this to look up the correct memory window and prepend the history
automatically. The session ID is never sent to the model.

## 6.6 RouterController memory wiring

```java
String sessionId = sessionIdExtractor.extract(request, conversationId, apiKey);
String response  = plannerAgent.plan(sessionId, prompt);
```

---

# 7. API Endpoints

| Path                   | Method | Format    | Description |
|------------------------|--------|-----------|-------------|
| `/v1/chat/completions` | POST   | OpenAI    | Main inference endpoint — Continue.dev, React apps, OpenAI-compatible clients |
| `/v1/messages`         | POST   | Anthropic | Inference endpoint for Claude Code |
| `/v1/messages/count_tokens` | POST | Anthropic | Approximate input-token count (`{"input_tokens": N}`) |
| `/v1/models`           | GET    | OpenAI/Anthropic | Returns list of available models / agents (format chosen by request header) |
| `/ollama/api/chat`     | POST   | Ollama    | Inference endpoint for OpenWebUI |
| `/mcp`                 | POST   | MCP JSON-RPC 2.0 | Single MCP endpoint — `tools/list` and `tools/call` are JSON-RPC methods (not separate paths) |
| `/api/status`          | GET    | JSON      | Health proxy — probes all cluster services in parallel |
| `/`                    | GET    | HTML      | Cluster dashboard |
| `/actuator/health`     | GET    | Spring    | Spring Boot health check |

---

# 8. Client Connection Settings

All clients connect to the M4 Mini router at `10.0.1.251:8080`. No client connects directly to
a model node.

## Claude Code

```bash
export ANTHROPIC_BASE_URL=http://10.0.1.251:8080
export ANTHROPIC_API_KEY=local
export ANTHROPIC_MODEL=llama3:70b
claude
```

## Continue.dev (IntelliJ)

Edit `~/.continue/config.json`:

```json
{
  "models": [{
    "title": "Private Cluster",
    "provider": "openai",
    "model": "private-cluster",
    "apiBase": "http://10.0.1.251:8080/v1",
    "apiKey": "local"
  }]
}
```

## OpenWebUI

Ollama Base URL: `http://10.0.1.251:8080/ollama`

## Custom React / React Native

```js
const client = new OpenAI({
  baseURL: 'http://10.0.1.251:8080/v1',
  apiKey: 'local',
  dangerouslyAllowBrowser: true,
});
// Add X-Session-Id header on every request for memory continuity:
// headers: { 'X-Session-Id': userSessionId }
```

## MCP server (Claude Code tools)

Add to `~/.claude.json` (not `~/.claude/settings.json`):

```json
{
  "mcpServers": {
    "private-cluster": {
      "type": "http",
      "url": "http://10.0.1.251:8080/mcp",
      "timeout": 600000
    }
  }
}
```

---

# 9. Additional LangChain4j Capabilities (Not in Current Design)

## Streaming Responses

Agents can stream tokens back to the client as they are generated rather than waiting for the
full response. This requires changing the `@AiService` return type to `TokenStream` and the
controller to use Server-Sent Events. Most clients that use the OpenAI format already support
streaming via the `stream: true` request flag.

## Document Ingestion Pipeline

LangChain4j includes a full ingestion pipeline for populating the Qdrant vector store.
Documents can be loaded from the filesystem, URLs, S3, or GitHub; split into chunks; embedded
using AllMiniLM-L6-v2; and stored in Qdrant. A `DocumentIngestionService` could expose a
`POST /ingest` endpoint for adding documents to the RAG knowledge base at runtime.

## Guardrails

Input and output guardrails can be added to any `@AiService` to validate requests before they
reach the model and responses before they are returned to the client.

## Output Parsers

Rather than returning raw strings, `@AiService` methods can return typed Java objects.
LangChain4j instructs the model to respond in JSON and deserialises the response automatically.
Useful for structured outputs like a `CodeReviewResult` record.

## Image / Multimodal Input

LangChain4j supports multimodal inputs (text + image) for models that accept them.

---

# 10. Implementation Order

1. `ClusterConfig.java` — wire all `OllamaChatModel` beans and the Qdrant `ContentRetriever`.
2. Agent interfaces — `PlannerAgent`, `CoderAgent`, `Critic1Agent`, `Critic2Agent`, `RagAgent`,
   `FastAgent`.
3. `ChatMemoryConfig.java` — define `ChatMemoryProvider` beans.
4. `SessionMemoryStore.java` — implement in-memory store with eviction.
5. `SessionIdExtractor.java` — implement per-client ID strategy.
6. Update each `@AiService` interface to add `@MemoryId` parameter.
7. `FormatAdapter.java` — Anthropic ↔ OpenAI ↔ Ollama request/response translation.
8. `RouterController.java` — classification and dispatch logic; call `SessionIdExtractor`.
9. `McpController.java` — `deep_code_review` and `generate_with_plan` tools.
10. `DashboardStatusController.java` — `/api/status` with parallel health probes.
11. `static/index.html` — dashboard page.
12. Integration tests — verify each agent responds correctly against live cluster nodes.

---

# 11. Cluster Dashboard Page

The Spring Boot router serves a single landing page at `http://10.0.1.251:8080/` that links to
all cluster dashboards and shows a live status indicator for each service.

The page is a self-contained HTML file under `src/main/resources/static/`. It uses a small
`fetch()` loop that calls `GET /api/status` every 30 seconds and updates a coloured dot next to
each service link.

## 11.1 Dashboards and service links

| Service                       | URL                                   |
|-------------------------------|---------------------------------------|
| Cluster Dashboard (this page) | http://10.0.1.251:8080/               |
| Exo Dashboard (M4 Mini)       | http://10.0.1.251:52415               |
| Qdrant Dashboard (NAS)        | http://10.0.0.254:6333/dashboard      |
| Spring Boot Actuator          | http://10.0.1.251:8080/actuator/health |
| Ollama — M4 Mini              | http://10.0.1.251:11434/api/tags      |
| Ollama — Mac Pro              | http://10.0.1.250:11434/api/tags      |
| Ollama — 2018 Mac Mini        | http://10.0.1.248:11434/api/tags      |
| Ollama — Intel Mini #1        | http://10.0.1.252:11434/api/tags      |
| Ollama — Intel Mini #2        | http://10.0.1.253:11434/api/tags      |

## 11.2 Implementation

### DashboardStatusController.java

`GET /api/status` — probes all eight service endpoints in parallel using `CompletableFuture` and
Java's `HttpClient` with a 2-second connect timeout. Returns a JSON map of service key → `"up"`
or `"down"`. The browser cannot directly ping cross-origin endpoints, so the router acts as a
proxy.

### src/main/resources/static/index.html

Self-contained HTML + CSS + JS. Dark theme. CSS grid layout (2–3 columns by viewport width).
One card per service with the service name, description, URL (clickable, opens in a new tab),
and a coloured status dot (green = up, red = down, grey = checking). Polls `/api/status` every
30 seconds. No framework, no external dependencies — the page works without internet access.

---

# Appendix: Changes from v6 → v7

| # | Original (v6) | Corrected (v7) | Reason |
|---|---|---|---|
| 1 | BOM version `1.13.1` | `1.0.0-beta1` | `1.13.1` does not exist; `1.0.0-beta1` is the current LangChain4j release |
| 2 | Dependency `langchain4j-ollama` | `langchain4j-ollama-spring-boot-starter` | The bare library omits Spring Boot auto-configuration; the starter artifact is required |
| 3 | Tokenizer: `OllamaTokenizer` | `SimpleTokenizer` (inline) | `OllamaTokenizer` does not exist in LangChain4j 1.0.0-beta1 |
| 4 | `Tokenizer` interface: one abstract method | Five abstract methods | The actual interface requires `estimateTokenCountInText`, `estimateTokenCountInMessage`, `estimateTokenCountInMessages`, `estimateTokenCountInToolSpecifications`, `estimateTokenCountInToolExecutionRequests` |
| 5 | Section 5.2: dangling `String review(...)` line outside any interface | Removed | Copy-paste artifact in the original doc; not valid Java |
| 6 | `FastAgent.classify`: `@UserMessage` on both method and parameter | `@UserMessage` template on method; `@V("prompt")` on parameter | LangChain4j does not allow `@UserMessage` on both the method and a parameter simultaneously |

# Appendix: Changes from v7 → v8

| # | v7 design | v8 correction | Reason |
|---|---|---|---|
| 1 | All `@AiService` interfaces used bare `@AiService` (AUTOMATIC wiring) | All use `wiringMode = AiServiceWiringMode.EXPLICIT` | With five `OllamaChatModel` beans in context, AUTOMATIC mode fails at startup with an ambiguity error — it cannot determine which model to inject into which agent |
| 2 | FastAgent and RagAgent had no named model bean | New `fastModel` bean added to `ClusterConfig` | EXPLICIT wiring requires a bean name string; the auto-configured `OllamaChatModel` bean has no stable name that can be used in `@AiService(chatModel = "...")`. The `fastModel` bean reads from the same `langchain4j.ollama.chat-model.*` properties, so no new properties are added |
| 3 | `@AiService` did not name the `chatMemoryProvider` bean | Each interface now specifies `chatMemoryProvider = "agentMemoryProvider"` | EXPLICIT mode only injects what is explicitly named. Without naming the provider, no session memory is wired and LangChain4j throws `IllegalConfigurationException` at startup |
| 4 | `RagAgent` did not name the `contentRetriever` bean | `RagAgent` now specifies `contentRetriever = "contentRetriever"` | Same reason — EXPLICIT mode skips the retriever unless it is named in the annotation |
| 6 | `FastAgent.classify`: `@UserMessage` on both method and parameter | `@UserMessage` template on method only | LangChain4j does not allow `@UserMessage` on both the method and a parameter simultaneously |
