# Ai-router — change history

Dated history and incident notes moved out of `CLAUDE.md`, which describes the code as it is now.
Grouped by topic, newest first within each topic. These record *why* the code is the way it is;
for current hosts and models see `~/git/ai/cluster-build/config/cluster.properties` and
`src/main/resources/backends.properties`.

## Cluster topology and hardware

- **2026-10-30 — reranker moved to defiant's GPU.** The `reranker` service (`bge-reranker-v2-m3`,
  568 M params) moved from the M2 Max, where it ran on CPU (the 32GB machine's GPU memory is taken
  by the critics' model), to the 128GB M1 Ultra (`--device mps`): 20 chunks went from ~2.4 s to
  ~0.3 s (0.4–0.65 s while a model is generating on the same GPU). It costs ~2.5 GB of memory.
  Before that it had replaced the TEI Docker container on the Intel Mini (original design:
  `documentation/historical/Reranker_TEI_Design.md`).
- **2026-10-27 — router moved off the M4 Mini.** The router moved from the M4 Mini (`shuttle`,
  10.0.1.251) to the 128GB M1 Ultra (`defiant.blantz.net`), installed in `~/router`. The M4 Mini is
  now a dedicated ChannelsDVR server and no longer part of the cluster (it swapped badly as router
  host with 16GB). The fast model moved with it and shares defiant's main Ollama (:11434) with the
  brainiac model.
- **2026-10-26 — Flux moved to its own Ollama 0.32.5 on defiant.** Flux had run on the M4 Mini,
  where the pinned model pushed the 16GB machine into heavy swap. Ollama 0.32.6+ removed image
  generation (`image generation models are not currently supported`), so defiant runs a second,
  image-only Ollama 0.32.5 on :11435 with its own models directory. The M4 no longer needs Ollama
  0.32.5.
- **2026-10-23 — vision shares the critics' model; critics stop thinking.** The `m2max-vision` role
  moved from `qwen2.5vl:7b` to the critics' `qwen3.6:35b-mlx` (native vision): the two models did
  not fit together on the M2 Max, and loading qwen2.5vl evicted the critics' model. Vision requests
  now share the critics' loaded model (an image request can queue behind a review), and the
  passthrough sends `reasoning_effort: "none"` (Ollama's OpenAI endpoint ignores `think: false`).
  The same day the four critic beans got `.think(false)`: with thinking on, qwen3.6 spent the whole
  numPredict=2048 budget reasoning and every review came back empty.
- **2026-10-23 — image timing on the M4.** Prompt enhancement adds ~8 s; Flux took ~45 s at
  512×512 and ~3½ min at the model's default size (`cluster.image.width/height=0`), measured on the
  16GB M4 before Flux moved to defiant.
- **Brainiac split onto the 128GB Ultra.** `ultra-strong` (brainiac / StrongAgent) moved from the
  original 64GB Ultra (10.0.1.246, `qwen3.6:35b-mlx`) to the second, 128GB M1 Ultra on
  `gpt-oss:120b`, so StrongAgent's tool-calling traffic no longer queues behind Plan/Code on the
  same GPU. The old entry is kept commented out in `backends.properties` as a cold fallback. See
  `documentation/historical/cluster-m1-ultra2-128gb-strong-dedication.md` for the migration rationale
  and the critic fallback option (reverting to `qwen2.5:32b`).
- **MLX model swap.** `ultra-plan`/`ultra-code` moved from `qwen3:32b` to `qwen3.6:35b-mlx`
  (MLX-quantized MoE, ~3B active params per token) once Ollama's native MLX backend was enabled,
  after manual validation against the prior model (the coder now runs `qwen3.8:27b-mlx`). The
  critics moved from `qwen2.5:32b` to `qwen3.6:35b-mlx` (the M2 Max has noticeably less memory
  headroom than the 64GB Ultra).

## Services split out of the router

- **2026-11 — Mealie recipe helper moved out.** The `/mealie` page and its API became the separate
  `~/git/ai/mealie-helper` service (`cluster.mealie-helper.url`, port 8084). It calls `/v1/messages`
  (`brainiac`) and `/v1/chat/completions` (`vision`) from its backend, so it needs no CORS entry;
  the router only redirects `/mealie` there (`config/MealieHelperWebConfig`) and shows its
  dashboard card. The generic chat clients it shared with the router moved to `~/git/ai/cloud-chat`
  (`net.blantz:cloud-chat`, package `net.blantz.cloudchat`).
- **2026-11 — Spock moved out.** The chat web app and its saved-conversation API became the
  separate `~/git/ai/spock` service (`cluster.spock.url`, port 8083). The router only allows Spock's
  origin on `/v1/**` (CORS) and redirects `/chat` there (`config/SpockWebConfig`).

## Protocol layer (frontend-protocols)

- **2026-11-07 — frontend-protocols 3.0: one chat flow.** The library now decodes each request
  into a `ChatRequest` and calls `ClusterService.chat` (the `ChatBackend` SPI). Before 3.0 each
  protocol service combined 14 `DispatchService` methods its own way, and the library called
  Ollama itself for the fast stream. Changes that came with it:
  - every protocol resolves with its session (Ollama and Anthropic used a sessionless resolve);
  - Ollama clients' resent conversation now replaces session memory via `useClientHistory`
    (OpenAI only before);
  - the image-edit marker for follow-ups applies to Ollama too (OpenAI only before);
  - errors use each protocol's error shape (`ProtocolErrorAdvice`, in-band once streaming) —
    before, an OpenAI/Anthropic stream failure just cut the stream and an Ollama one was swallowed;
  - `LocalConfig` moved from the library into the router (`config/LocalConfig`), with
    `ProgressContext` → `utils/` and `MissingToolArgumentsException` → `tools/`;
  - `ToolCallSupport` took over what was frontend-protocols' `ProtocolUtils`.

## Routing

- **2026-11-07 — routing classes split out of `ClusterService`.** `dispatch()` became a thin facade
  over `RouteResolver`, `KeywordToolDispatcher`, `CategoryRouter` + `RouteHandler`s,
  `RegistryDispatcher`, `StrongAnswerService`, `ConversationMemoryService`, etc.
- **2026-11-07 — one tool step.** Every route runs `KeywordToolDispatcher.toolStep` once per
  request. Before, `dispatch` ran only the direct match without recording it to memory, the
  category route ran it again with the context match, and a failed tool ran twice.
- **2026-11-07 — semantic router** (`classifier/SemanticRouter`, now the default
  `cluster.routing.classifier=semantic`). Eval at introduction: original keyword 0.703 / semantic
  0.921 on `eval.tsv`, holdout 0.667 / 0.909; false tool runs over all 134 rows keyword 3,
  semantic 1. The tool bar (score ≥ 0.30, margin ≥ 0.15) was picked by leave-one-out: it sent ≤ 1
  of 206 non-tool examples to a tool, vs 7 at the route bar.
- **2026-11-07 — "what does X say about Y" → RAG.** Such questions sit far from the stored wording
  ("What does Baeldung Say about JPA?" probed 0.42), and the fast model then invented facts
  ("formerly Codewars"). Searching with just the topic helped: "How does Memory Alpha describe the
  Borg Queen?" kept 0 of 20 chunks through the reranker, "the Borg Queen" kept 6. With no chunks
  at all the 4B model answered from memory and invented details, hence the
  `NO_MATCHING_DOCUMENTS` line.
- **2026-11-07 — `web_search` narrowed.** A plain "who is X?" or "what happened at Y?" is left to
  the classifier and RAG probe (it used to be web-searched). `generate_image` matches its verbs
  and nouns as whole words ("withdrawing" no longer counts).
- **2026-11-07 — verification skipped for grounded answers.** The StrongAgent verify pass is
  skipped when the answer is grounded in retrieved chunks or a successful tool result: the
  verifier sees only the question and the answer, so it can't check those, and the check plus
  rewrite cost ~16 s.
- **2026-10-30 — probe widened.** Longer questions containing "what is / who was / when did / how
  do I…" or starting with a question word go to the RAG probe — "who designed the Enterprise-D's
  warp core?" used to fall through to brainiac.
- **2026-10-29 — RAG probe introduced and calibrated.** Wiki questions scored 0.63–0.76, general
  ones 0.43–0.58 (threshold 0.60). Before this, every short prompt and "what is…" question went to
  FastAgent, which made up answers about wiki topics (IDIC → "Intelligent Data Integration and
  Computing").

## Streaming

- **2026-11-07 — brainiac streams** (local provider, OpenAI and Ollama formats) via
  `StrongAgent.chatStream`.
- **2026-11-07 — streaming runs MCP tools on the fast route.** Before, streaming OpenAI `auto`
  answered "what's the weather in Boston?" and "who is…" questions from the model's weights,
  because the live fast stream skipped tool detection.
- **2026-10-30 — RAG streams progressively** (OpenAI and Ollama formats) from
  `RagAgent.answerStream`, starting ~0.5–1 s after retrieval instead of arriving whole.
- **2026-10-29 — streaming `auto` is classified.** Previously streaming `auto` always streamed
  from the fast model, bypassing the classifier.
- **2026-10-23 — Ollama fallback narrowed.** Before, `ollama.fallback-category` caught everything
  that wasn't a specialist alias, including `fast` and `auto`; now only unrecognised model names.

## Narration

- **2026-11-07 — narration prompt includes the question.** Before, the prompt said "provide a
  concise, conversational response based on this data" without the question, and every
  web-search answer opened with "Based on the search results…".

## Chat memory and sessions

- **2026-11-07 — follow-ups route with the previous question** (`classifier/FollowUp`). Measured:
  the Baeldung continuation scored 0.58 with question + prompt and 0.79 with the previous answer's
  opening, while a general follow-up stayed at 0.43. Before, "who is famous for completing it?"
  after a Kessel Run question web-searched the bare follow-up, "what does its symbol look like?"
  after IDIC missed the RAG probe, and "provide me a more detailed contents of the course" took
  47 s on a web-searching brainiac although the course outline is in the knowledge base.
- **2026-11-07 — conversation-derived session ids.** OpenAI clients that send no session id get
  one from the first user message (`SessionIdExtractor.fromConversation`). Before, each turn got a
  random session and the agents' memory started empty every time. The live fast stream on the
  OpenAI path also started sending Ollama the earlier turns; before it was stateless, so a
  follow-up like "summarize that course" had nothing to refer to.

## Dependencies and configuration

- **2026-10-23 — cloud brainiac models**: `llama-3.3-70b-versatile` (Groq), `gemini-3.8-flash`,
  `claude-sonnet-5-5` (check `application.properties` for the current ones).
- **LangChain4j 1.19.0 bump — `truncate(false)`.** `OllamaBaseChatModel` gained the `truncate`
  builder option in 1.19.0; it was set on every Ollama bean then so over-long prompts fail loudly
  instead of being silently truncated by Ollama.
- **Logback pin.** The LangChain4j BOM 1.0.0-beta1 hard-coded `logback-classic:1.3.14`, which was
  incompatible with Spring Boot's logback-core 1.5.x (`AbstractMethodError` at startup), so
  `build.gradle` pins both logback artifacts; the pin now tracks Spring Boot 3.5.16's 1.5.34.
- **Spring Boot 3.5.3 → 3.5.16** (Boot 4 deferred — LangChain4j still requires Jackson 2).
- **2026-11-21 — Spring Boot 3.5.16 → 4.2.0** (Spring Framework 7.1, Tomcat 11): Jackson 2 kept
  through `spring-boot-jackson2`; LangChain4j 1.23.0 → 1.24.0 with `langchain4j-spring-boot4-starter`;
  logback pin 1.5.34 → 1.6.6; gRPC now Boot-managed (1.84.1), the 1.73.0 force removed.
- **`ToolConfig`** was renamed from the former `ExternalMcpConfig`.
- **Temp files.** `mcp-*.jar` (~24 MB each, extracted stdio MCP servers) and Tomcat's
  `tomcat.8080.*` / `tomcat-docbase.8080.*` dirs used to pile up in `java.io.tmpdir`, one set per
  restart; mcpclient's `StaleJars` and `TomcatDirectoriesConfig` now clean them up.

## Moved from CLAUDE.md on 2026-12-16 (cluster-build#46)

The last history sentences in `CLAUDE.md`, which now says only what the code does.

- **Client tools.** The router's synthetic `tool_use` / `tool_result` flow for Claude Code and
  other tool-offering clients (`ClientToolResponder`) was removed in Ai-router#25; every such
  client takes the native tool calling path.
- **Art server.** It ran on defiant's loopback until 2026-12-13, with the strong chat model
  unloaded while pictures were painted; since then it is on the 64 GB Studio.
- **Morning briefing.** `BriefingLiveTest` on 2026-11-22: 45 items, 17 stories in 5 topics, 54 s,
  mailed.
- **Tool matching.** An attached file's "Creates …" and "app" used to trigger `create_app`
  (found 2026-11-11 testing Spock projects); fenced code is now left out of matching
  (`ToolMatchText`). Filling arguments by parameter name replaced per-tool cases left from the
  router's old built-in review tools, which sent `path`/`code` to git-agent tools that take `ref`
  (fixed 2026-11-11).
- **Side requests.** Before frontend-protocols 3.3.1, Claude Code's progress summary ("Current
  state: …") matched `web_search` and sent the task text to SearXNG.
- **Late MCP servers** (fixed 2026-11-11). A server unreachable at startup stayed invisible until
  a restart.
- **Skills.** The system prompt once listed the skills; that catalogue told local models to call
  `activate_skill`, which they can't.
- **gRPC.** Before Boot 4.2.0 managed grpc-java, the build forced grpc-netty-shaded 1.73.0.
