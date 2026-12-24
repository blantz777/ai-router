# Feedback, metrics, traces and logs

Reference for the router, moved out of `CLAUDE.md` (Ai-router#46). A section named in quotes
that isn't in this file is found through the table "Reference by topic" in `CLAUDE.md`.

## Feedback on answers (spock#12)

Every chat request is traced while it runs (`feedback/RequestTrace`, on the request's thread);
one whose body has `metadata.request_id` (Spock sends one, for the router's presets) is kept
afterwards. The trace holds the route
(`CategoryRouter`, the fast stream, native tools, structured output), the models that answered
(`TokenUsageMetrics`; the fast stream's own), the chunks retrieval gave the model
(`QdrantDirectRetriever`) and the keyword or MCP tool that ran (`KeywordToolDispatcher`). The
newest 2,000 traces stay in memory. `POST /v1/feedback` `{"request_id", "rating": "up"|"down",
"note"?}` (under `/v1` for Spock's CORS) appends one JSON line to `cluster.feedback.log-file`
(`~/ai-env/router/feedback.jsonl`) with the vote, the note (at most 2,000 characters) and the trace
(each model with its node), and counts `airouter_feedback_total{rating, route}`. At
`cluster.feedback.max-bytes` (10 MB) the file is set aside as `feedback.jsonl.1`, replacing the one
set aside before, and started again (Ai-router#43). A changed vote
is another line; the newest wins. An agent's model call that ends on another thread (a streamed
answer finishes on the HTTP client's thread; a failover attempt starts there) still reaches its
request: `TokenUsageMetrics.onRequest`, on the request's thread, ties the call's LangChain4j
invocation id to the request, and the answer's model is recorded by that id
(`RequestTrace.invocation` / `model(UUID, …)`; `FailoverStreamingChatModel` passes the id in each
attempt's options, since LangChain4j keeps it in a thread-local). A streamed answer's tool calls
and the model call after them also run on the HTTP client's thread, where LangChain4j does set that
thread-local (`CurrentInvocation`, internal API): a thread with no request of its own records into
the request its invocation is tied to, and `Spans` opens its spans (`tool.call`, `gate.wait`,
`model.call`) under the span current when the invocation started. The review route's second critic
runs under `RequestTrace.carrying` and `Spans.carrying`, so its model, node and spans belong to the
request (Ai-router#32).

## Metrics (Ai-router#1 phase D)

`/actuator/prometheus`, scraped by Prometheus on mini3 (cluster-build `ops/monitoring`, which adds
the `application` and `host` labels; plan: cluster-build `docs/Observability_Plan.md`). Package
`metrics`; meters on Micrometer's global registry (`RouterMeters`), like the older `airouter_*`
counters. Prometheus names: dots become underscores, counters end in `_total`, timers in
`_seconds_*`.

- **Chat** (`ChatMetrics`, around `ClusterService.chat`'s sink): `router_chat_requests_total` and
  `router_chat_duration_seconds` (histogram) by `route, model, node, protocol, client, stream,
  outcome` (ok / error / cancelled / refused); `router_chat_ttft_seconds` (first text or tool
  call); `router_chat_tokens_in_total` / `_out_total` and `router_chat_tokens_per_second`, from the
  answer's `Done` (Ollama's counts). Route, model and node are what `RequestTrace` saw on the
  request's thread (`NodeGates.acquire` records the node, `CloudGate` the cloud model and node
  `cloud`); a streamed agent answer and the second critic count too (Ai-router#32, see "Feedback on
answers"). The raw-HTTP paths (`FastStreamService`, `BackgroundChat`, `NativeToolService`) don't
go through LangChain4j's listeners and are unaffected.
  `client` comes from the User-Agent (`ClientTag`: claude-code, gemini-cli, java, ollama, python,
  curl, browser, other, none), held by a filter in an inheritable thread-local and carried into
  Spring's task executor by a `TaskDecorator`; a request with `metadata.request_id` is `spock`.
- **Tools and skills:** `router_tool_calls_total{tool, server, outcome}` and
  `router_tool_duration_seconds{tool, server}` (`ClusterMcpTools.dispatchToolCall`: keyword
  dispatch and `/mcp`; `LlmToolAdapter`: StrongAgent's tools); `router_skills_injected_total{skill}`.
- **Ollama** (`OllamaPsMetrics`, fed by `BackendHealthMonitor`'s `/api/ps` every 30 s):
  `ollama_model_loaded_bytes{node, model, num_ctx}`, `ollama_model_loads_total{node, model}` (a
  model appearing or its context length changing between probes, not counted on the first probe),
  `ollama_up{node}`. Nodes are named by their gate id, as in `router_chat_in_flight`.
- **RAG:** `router_rag_retrieval_duration_seconds{collection}`, `router_rag_chunks{collection}`,
  `router_rag_empty_total{collection}` (retrievals past the relevance gate that kept nothing; one
  the gate stops isn't counted), `router_rag_rerank_duration_seconds{collection}`,
  `router_codesearch_reindex_total{repo, outcome}`.
- **Cloud:** `router_cloud_calls_total{provider, model, outcome}` (ok / error / refused),
  `router_cloud_cost_usd_total{provider}`, `router_cloud_budget_remaining_usd` (NaN with no cap).

Histogram buckets are set for the timers in `application.properties` (`management.metrics.
distribution.*`).

### Traces (Ai-router#1 phase G)

Spans go to Tempo on the NAS (cluster-build `ops/monitoring/README.md`, "Logs and traces"):
build-logic adds Micrometer Tracing on OpenTelemetry to every app, and `cluster.properties` sets
the OTLP endpoint and samples every request. Spring's HTTP server span is each request's root
(`/actuator` requests aren't exported). The router's own spans (`metrics/Spans`, static like
`RouterMeters`; `MetricsConfig` hands it Spring's `Tracer`, `Tracer.NOOP` until then and in tests):

- `chat` (`ChatMetrics.run`): tags `protocol, stream, client, request_id` (Spock's
  `metadata.request_id`, so a Spock answer's trace can be searched), and at the end `route, model,
  node, outcome, tokens.in, tokens.out`; events `first text` / `first tool call`; the error.
- `gate.wait` (`NodeGates.acquire`: `node, model, priority`; failed on `NodeBusyException`) and
  `model.call` (from the slot until its permit closes, so a stream's whole length).
- `rag.retrieval` (`collection, hits, kept`) and `rag.rerank` (`collection, candidates`) in
  `QdrantDirectRetriever`; `tool.call` (`tool, server`) in `ClusterMcpTools.dispatchToolCall` and
  `LlmToolAdapter`.
- On the current span: `skill` (`SkillMatcher`), `cloud.provider`, `cloud.model`,
  `cloud.cost_usd` (`CloudGate.record`) and a `cloud refused: <provider>` event.

The task decorator carries the OpenTelemetry context into Spring's task executor with the client
tag, so a stream's spans stay under their request. Log lines carry `[traceId-spanId]` (Boot's
correlation pattern), which Alloy turns into Loki's `trace_id`.

## Access logging

The router's own log is `~/ai-env/router/router.log` (the previous run's is `router.log.last`);
`run.sh` also keeps each run's log as `logs/router-<time>.log` and prunes those and the access logs
after 30 days (cluster-build#20).

Tomcat's access log is enabled and writes one line per request to `~/ai-env/router/logs/ai-router-access.yyyy-MM-dd.log`:

```
2026-06-13 20:34:47 192.168.1.50 "POST /api/chat HTTP/1.1" 200 142 3821ms
2026-06-13 20:34:47 192.168.1.50 "GET /api/tags HTTP/1.1" 200 318 2ms
```

Fields: timestamp, client IP, request line, HTTP status, response bytes, elapsed ms.

Controlled by `application.properties`:
```properties
server.tomcat.accesslog.enabled=true
server.tomcat.accesslog.directory=${user.home}/ai-env/router/logs
server.tomcat.accesslog.prefix=ai-router-access
server.tomcat.accesslog.suffix=.log
server.tomcat.accesslog.file-date-format=.yyyy-MM-dd
server.tomcat.accesslog.pattern=%{yyyy-MM-dd HH:mm:ss}t %a "%r" %s %b %Dms
server.tomcat.accesslog.rotate=true
server.tomcat.accesslog.rename-on-rotate=true
```

To tail live:
```bash
tail -f ~/ai-env/router/logs/ai-router-access.$(date +%Y-%m-%d).log
```

## Temp-directory housekeeping

- **`mcp-*.jar`** (~24 MB each): bundled stdio MCP servers (`src/main/resources/mcp/*.jar`, e.g.
  mcpsample) are copied out of the fat jar into `java.io.tmpdir` and run as `java -jar <tmp>`
  subprocesses by `ExternalMcpRegistry` / `PluginRegistry`. `McpClientSupport.extractJar`
  (mcpclient) deletes stale `mcp-*.jar` once per JVM, before its first extraction (`StaleJars`).
- **Tomcat dirs**: `TomcatDirectoriesConfig` points embedded Tomcat's base dir and document root
  at fixed dirs under `router.tomcat.dir` (default `~/ai-env/router/tomcat/{base,docbase}`) and
  removes this port's random-named `tomcat.8080.*` / `tomcat-docbase.8080.*` leftovers at startup.
