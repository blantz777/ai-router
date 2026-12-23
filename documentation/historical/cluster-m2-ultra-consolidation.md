# Cluster Architecture Note: M1 Ultra 64GB Consolidation

**Status:** Decision record — updated June 2026
**Scope:** AI-router personal inference cluster
**Context:** Mac Studio M2 Max 32GB in service (10.0.1.247); Mac Studio M1 Ultra 64GB in service (10.0.1.246)

-----

## Summary

Adding a Mac Studio M1 Ultra (64GB unified memory, ~800 GB/s bandwidth) to the cluster changes the design intent rather than simply adding capacity. The current topology is distributed **out of necessity** — no single node can hold `llama3:70b`, so the Planner role lives on the 2013 Mac Pro and work fans out from there. A 64GB node removes that constraint and shifts the architecture from *distribute-because-required* to *consolidate-onto-capable-nodes*.

The result is a smaller, faster, lower-power cluster: the Ultra runs `qwen3:32b` (Q4_K_M, ~20 GB) serving both the StrongAgent (primary day-to-day traffic) and PlannerAgent via a thinking-mode toggle, alongside `qwen2.5-coder:32b` (~20 GB) — both models resident simultaneously with ~22 GB headroom. The M2 Max 32GB becomes the parallel/support node (upgraded Critics + RAG), and the legacy Intel hardware retires. Exo / memory pooling is explicitly ruled out — see section 4.

**Note on model choice:** The original plan targeted `qwen3:235b-a22b` (Q3_K_M, ~103 GB) for the M2 Ultra 128GB. The M1 Ultra 64GB cannot fit that model at any reasonable quantization (Q2_K_M would be ~75+ GB). The Qwen3 dense lineup caps at `qwen3:32b` — there is no `qwen3:32b` in Ollama. At Q4_K_M `qwen3:32b` is ~20 GB, leaving ~42 GB headroom when loaded alone, or ~22 GB when co-resident with `qwen2.5-coder:32b`. Both models stay in memory simultaneously — no model swapping required. Quality impact vs. a hypothetical 72B is real on complex multi-step planning; for general chat, RAG, and code generation the gap between Qwen3:32b and older 70B-class models is negligible, and Qwen3:32b outperforms `qwen2.5:72b` on most reasoning benchmarks despite fewer parameters.

-----

## Pre-consolidation baseline (historical reference)

|Role         |Node           |Model(s)                          |Constraint                              |
|-------------|---------------|----------------------------------|----------------------------------------|
|Router / head|M4 Mac Mini    |— (LangChain4j `RoutingChatModel`)|OK                                      |
|Planner      |2013 Mac Pro   |`llama3:70b`                      |**Bottleneck** — Intel, EOL, slow on 70B|
|Coder        |2018 Mac Mini  |`qwen2.5-coder:32b`               |Workable, dated                         |
|Critic A     |Intel Mac Mini |`mistral:7b`                      |Parallel critic                         |
|Critic B     |Intel Mac Mini |`deepseek-coder:6.7b`             |Parallel critic                         |
|RAG store    |Synology DS423+|Qdrant (`/volume1/docker/qdrant`) |OK                                      |

Network: `255.255.0.0` subnet; macOS nodes on `launchd`, Linux nodes on `systemd`; bash throughout. Ollama-per-node (RPC RAM-pooling previously abandoned due to interconnect limits on the legacy machines).

-----

## Current topology (as of June 2026)

|Role / backend id|Node|Model(s) / Function|IP|
|---|---|---|---|
|Router / head (`m4`)|M4 Mac Mini|LangChain4j `RoutingChatModel`, MCP server, FastAgent (`qwen2.5:7b`), image gen|10.0.1.251|
|Strong + Plan + Code (`macstudio-*`)|Mac Studio M2 Max 32GB|`qwen3:30b-a3b` (strong/plan), `qwen2.5-coder:32b` (code)|10.0.1.247|
|Critics (`mini1`, `mini2` backend ids)|M4 Mac Mini|Both backend IDs resolve to 10.0.1.251 Ollama — naming is a holdover from the prior topology|10.0.1.251|
|Services (physical Intel Mini #1)|Intel Mac Mini #1|SearXNG search backend, Prometheus, RAG ingest pipeline — not running Ollama|—|
|Unused (physical Intel Mini #2)|Intel Mac Mini #2|No active role|—|
|Planner fallback (`macpro`)|Mac Pro|`llama3.2` — cold spare|10.0.1.250|
|Coder fallback (`mini3`)|2018 Mac Mini|`qwen2.5-coder:7b` — cold spare|10.0.1.248|
|RAG store|Synology DS423+|Qdrant (`/volume1/docker/qdrant`)|10.0.0.254|

**Naming note:** The router backend IDs `mini1` and `mini2` both point at the M4 Mac Mini (10.0.1.251) and are confusingly named — they predate the current layout. The physical Intel Mac Mini #1 (SearXNG / Prometheus / RAG ingest) and Mini #2 (unused) are separate machines not registered as Ollama backends.

-----

## What the M1 Ultra 64GB changes

### 1. It becomes the primary inference node and retires the weakest link

64GB at ~800 GB/s enables models the 2013 Mac Pro cannot approach in either size or throughput. The Ultra takes over the StrongAgent and Planner roles outright, which:

- Removes the current bottleneck (large models on Intel hardware).
- Eliminates the original motivation for the distributed/RPC design.
- Frees the 2013 Mac Pro and the Intel Minis to retire — fewer nodes, fewer failure points, lower power and noise.

### 2. Model selection: qwen3:32b replaces llama3:70b

`llama3:70b` was the Planner model because it was the largest that could fit anywhere in the old cluster. The Ultra enables significantly better options. The chosen model is **`qwen3:32b` at Q4_K_M quantization** — the largest dense Qwen3 model available in Ollama (the family has no 72B; the next step up is the `235b-a22b` MoE which cannot fit in 64GB):

| Property | Value |
|---|---|
| Total parameters | 32B (dense architecture) |
| Memory footprint at Q4_K_M | ~20 GB |
| Headroom with coder co-resident | ~22 GB (both 32B models loaded simultaneously) |
| Approximate throughput on M1 Ultra | ~40–60 tok/s |

The Qwen3:32b architecture delivers strong reasoning and instruction-following quality well above `llama3:70b` or `qwen3:30b-a3b`, and outperforms `qwen2.5:72b` on most reasoning benchmarks despite fewer parameters. For the small fraction of workload where planning tasks require reasoning over many simultaneous constraints, a 235B MoE model would outperform it — but for general chat, RAG Q&A, and code-generation pipelines, the gap is negligible.

### 3. Strong + Planner share one model via thinking-mode toggle

**StrongAgent is the primary workhorse** for day-to-day general queries. Since it handles the majority of cluster traffic, it belongs on the Ultra — not the M2 Max. The most efficient arrangement is a single `qwen3:32b` endpoint serving both roles with different system prompts:

- **StrongAgent** — system message opens with `/no_think`. Responses are direct and fast; the model does not emit a chain-of-thought block.
- **PlannerAgent** — system message opens with `/think`. The model performs extended reasoning before responding, appropriate for architectural planning and complex multi-step problems.

Same Ollama endpoint, same model, same memory footprint. No additional VRAM cost to support both roles.

### 4. Coder runs simultaneously — no model swapping required

`qwen2.5-coder:32b` at Q4_K_M is ~20GB. `qwen3:32b` is also ~20GB. Both fit simultaneously in 64GB (40GB total, ~22GB remaining for OS and KV cache). Ollama keeps both models resident; the pipeline **Strong → Plan → Code → Critic** never waits for a model swap.

This is a direct improvement over the originally planned 72B design, which required swapping models on every plan→code transition.

### 5. The M2 Max 32GB settles into a clean support role with upgraded critics

At 32GB / ~400 GB/s, the M2 Max is the right home for the genuinely parallel work — and with the Intel Minis retired, it gets upgraded critic models rather than inheriting `mistral:7b` and `deepseek-coder:6.7b`:

- **Critic A + Critic B**: `qwen2.5:32b` (~20GB) — a substantial quality jump over dual 7B critics. Both critic passes use the same model instance with different system prompts (correctness/bugs vs. design/security).
- **RAG embedding / ingest**: AllMiniLmL6V2 embedding for Qdrant upserts.
- **Fallback Coder**: If the Ultra is offline, the M2 Max can serve `qwen2.5-coder:32b` at reduced throughput.

Keeping the Critics off the Ultra preserves real concurrency: the Ultra handles the primary request path while the M2 Max runs both critic passes in parallel independently.

### 6. Exo / memory pooling — explicitly ruled out

**Decision: exo is not used in this cluster.**

Distributed memory pooling only earns its keep when no single node can hold the target model. The Ultra holds `qwen3:32b` at Q4_K_M well within its 64GB, so there is no model that requires pooling.

Additionally, exo's headline performance gains depend on **RDMA over Thunderbolt 5 with macOS 26.2**. The M1 Ultra Mac Studio is **Thunderbolt 4**, so RDMA is unavailable on this hardware regardless. Pooling the M2 Max onto the Ultra over TB4 would introduce synchronization overhead and reduce effective throughput. Two independent Ollama endpoints behind the router outperform any exo configuration achievable on these machines.

-----

## Target topology (M1 Ultra consolidation)

|Role|Node|Model(s) / Function|Memory used|
|---|---|---|---|
|Router / head|M4 Mac Mini|LangChain4j `RoutingChatModel`, model alias registry, MCP, FastAgent (`qwen2.5:7b`), image gen|~5 GB|
|**Strong + Planner**|**M1 Ultra 64GB**|`qwen3:32b` Q4_K_M — Strong uses `/no_think`, Planner uses `/think`|~20 GB|
|Coder (simultaneous)|M1 Ultra 64GB|`qwen2.5-coder:32b` — resident alongside qwen3:32b, no swap needed|~20 GB|
|Critics (parallel)|M2 Max 32GB|`qwen2.5:32b` — Critic A (correctness) + Critic B (design/security), parallel passes|~20 GB|
|RAG embedding|M2 Max 32GB|AllMiniLmL6V2 for Qdrant ingest; fallback Coder if Ultra offline|—|
|RAG store|Synology DS423+|Qdrant (`/volume1/docker/qdrant`) — unchanged|—|
|Services|Intel Mac Mini #1|SearXNG search backend, Prometheus, RAG ingest pipeline — not an Ollama backend|—|
|Retired|2013 Mac Pro, Intel Mac Mini #2|Cold spares or decommission|—|

This collapses a six-machine spread into a three-node Apple Silicon cluster. The Ultra handles ~95% of query traffic (Strong) plus the serial planning and coding stages. The M2 Max handles parallel critic passes and embedding. The M4 Mini remains the always-on router head.

-----

## Routing implications (LangChain4j)

- **StrongAgent and PlannerAgent** both point at the Ultra's Ollama endpoint with `model=qwen3:32b`. Their `@SystemMessage` annotations differ by the `/no_think` vs `/think` directive — no other code change.
- **CoderAgent** points at the same Ultra host, `model=qwen2.5-coder:32b`. Both models are resident simultaneously; no swap occurs.
- **Critic1Agent and Critic2Agent** both point at the M2 Max host, `model=qwen2.5:32b`. Two beans, same endpoint, same model — differentiated only by system prompt.
- Per-agent RAG `ContentRetriever` injection and per-agent `minScore` thresholds are unaffected.
- The model alias registry abstracts the physical layout, so router logic does not need structural change — only host/model target updates in `application.properties`.
- `TokenWindowChatMemory` per-session isolation is unaffected.

-----

## Considerations and trade-offs

- **Cost:** Both the M2 Max and M1 Ultra are now in service. Capital expenditure is complete.
- **Power/thermals:** Two Mac Studios drawing power concurrently — still modest and quiet for Apple Silicon, well below the legacy six-machine footprint. The M1 Ultra Mac Studio sustains full memory bandwidth indefinitely under load.
- **Model quality:** `qwen3:32b` is a strong dense model that outperforms `qwen2.5:72b` on most reasoning benchmarks despite fewer parameters. The quality gap vs. a 235B MoE is most noticeable on complex multi-constraint planning tasks; for the majority of traffic (general chat, RAG Q&A, code generation) it is negligible.
- **No model swap:** Both `qwen3:32b` (~20GB) and `qwen2.5-coder:32b` (~20GB) are resident simultaneously (40GB total), leaving ~22GB for OS and KV cache. The plan→code pipeline never waits for a model load.
- **KV cache headroom:** 22GB free with both models loaded. Comfortable for typical session lengths and concurrent requests.
- **Single-node dependency:** The Ultra carries Strong + Plan + Code. Keep the 2018 Mac Mini configured as a cold Coder fallback until the Ultra has run stable for a sustained period.
- **Concurrency:** Strong and Coder can now generate simultaneously with no memory contention — both models are already resident. If a future workload demands more throughput than a single Ultra can provide, the M2 Max can serve as an overflow node.
- **Bandwidth is the design driver:** The Ultra's 800 GB/s handles `qwen3:32b` at ~40–60 tok/s with both models resident. The M2 Max's 400 GB/s is appropriate for `qwen2.5:32b` critics where throughput is less critical than quality.

-----

## Migration path

1. ~~**Stand up M2 Max 32GB.** Pull `qwen2.5:32b`. Repoint Critic A and Critic B beans at the M2 Max host. Validate parallel critic passes against the router. Retire the Intel Minis.~~ **Done** — M2 Max in service at 10.0.1.247.
2. **Stand up M1 Ultra 64GB.** Pull `qwen3:32b` (Q4_K_M) and `qwen2.5-coder:32b`. Set `OLLAMA_KEEP_ALIVE=-1` on the Ultra. **Pending — see Phase 2 below for setup details.**
3. **Update agent system messages.** Add `/no_think` to StrongAgent's `@SystemMessage`; add `/think` to PlannerAgent's `@SystemMessage`.
4. **Repoint router beans.** In `application.properties`, update Strong, Planner, and Coder backend entries to the Ultra host. Critic entries already point at M2 Max from step 1.
5. **Verify end-to-end flow.** Test: Strong query → direct response. Plan query → thinking-mode response. Full pipeline: Plan → Code → dual Critic.
6. **Drain and decommission the 2013 Mac Pro.** Keep the 2018 Mac Mini configured as a cold Coder fallback (`qwen2.5-coder:32b` already pulled there) until the Ultra has run stable for a sustained period, then retire it.

-----

## Implementation

### Phase 1 — M2 Max: pull critic model, update properties, verify

The M2 Max (10.0.1.247) is already in the cluster running plan/code/strong. It will keep that role until the Ultra arrives. The only step now is pulling the upgraded critic model so it is ready to serve when the Ultra takes over.

**On the M2 Max (10.0.1.247):**
```bash
ollama pull qwen2.5:32b
# Verify the pull succeeded
ollama list | grep qwen2.5:32b
```

No router changes yet — the critics remain on the M4 Mini until Phase 3.

---

### Phase 2 — M1 Ultra: initial setup

**Static IP:** `10.0.1.246` (DHCP reservation assigned).

**On the M1 Ultra:**
```bash
# Install Ollama (download from ollama.ai, or via brew)
brew install ollama

# Prevent 5-minute idle eviction — keep models resident indefinitely
launchctl setenv OLLAMA_KEEP_ALIVE -1
# Restart Ollama after setting this

# Pull both models — both stay resident simultaneously (~40 GB total)
ollama pull qwen3:32b          # ~20 GB
ollama pull qwen2.5-coder:32b  # ~20 GB

# Verify both are listed
ollama list
```

**Confirm the 32b model responds:**
```bash
curl http://10.0.1.246:11434/api/generate -d '{
  "model": "qwen3:32b",
  "prompt": "Say hello in one sentence.",
  "stream": false
}' | python3 -m json.tool | grep response
```

---

### Phase 3 — Code changes: thinking-mode directives

Two files need edits. The `/no_think` and `/think` directives must be the **first line** of the system message.

**`src/main/java/net/blantz/airouter/agents/StrongAgent.java`** — prepend `/no_think`:
```java
@SystemMessage(
    """
        /no_think
        You are a highly capable assistant specialising in complex analysis, reasoning, and \
        detailed explanations. Answer thoroughly and precisely.

        Rules:
        - Respond with your actual answer only. Never include phrases like "Here's an example of \
        how you could respond" or any meta-commentary about your response.
        - Do not show example responses or hypothetical responses — just give your real answer.
        - Do not describe what you are about to do; just do it.
        - Do not mention that you are an AI or a language model unless directly asked.
        - For technical questions, be specific: include relevant details, trade-offs, and caveats.
        - If your knowledge or the provided context is incomplete or one-sided, use the available \
        web search tool to gather additional information before answering.
        """)
```

**`src/main/java/net/blantz/airouter/agents/PlannerAgent.java`** — prepend `/think`:
```java
@SystemMessage(
    """
        /think
        You are a senior software architect. Your role is to break complex tasks into a clear,
        numbered implementation plan before any code is written. Be thorough: identify subtasks,
        dependencies, risks, and the order of execution. Output only the plan — do not write code.
        """)
```

Also update the Javadoc in both files to reference the new model and host.

---

### Phase 4 — `application.properties`: repoint all backends

Replace the current `backends[*]` block with the following. The Ultra takes indices 0–2 (highest priority for plan/code/strong). The M2 Max takes indices 3–4 (review). Mac Pro and 2018 Mini are demoted to commented-out fallbacks.

```properties
# ── M1 Ultra 10.0.1.246 — primary inference ──────────────────────────────────
backends[0].id=ultra-strong
backends[0].url=http://10.0.1.246:11434
backends[0].role=strong
backends[0].label=Strong - qwen3:32b - M1 Ultra
backends[0].default-model=qwen3:32b
backends[0].timeout=300s

backends[1].id=ultra-plan
backends[1].url=http://10.0.1.246:11434
backends[1].role=plan
backends[1].label=Planner - qwen3:32b - M1 Ultra
backends[1].default-model=qwen3:32b
backends[1].timeout=300s

backends[2].id=ultra-code
backends[2].url=http://10.0.1.246:11434
backends[2].role=code
backends[2].label=Coder - qwen2.5-coder:32b - M1 Ultra
backends[2].default-model=qwen2.5-coder:32b
backends[2].timeout=300s

# ── M2 Max 10.0.1.247 — critics + RAG ────────────────────────────────────────
backends[3].id=macstudio-critic1
backends[3].url=http://10.0.1.247:11434
backends[3].role=review
backends[3].label=Critic 1 - qwen2.5:32b - M2 Max
backends[3].default-model=qwen2.5:32b
backends[3].timeout=300s

backends[4].id=macstudio-critic2
backends[4].url=http://10.0.1.247:11434
backends[4].role=review
backends[4].label=Critic 2 - qwen2.5:32b - M2 Max
backends[4].default-model=qwen2.5:32b
backends[4].timeout=300s

# ── M4 Mini 10.0.1.251 — router head, fast path, images ──────────────────────
backends[5].id=m4
backends[5].url=http://10.0.1.251:11434
backends[5].role=fast
backends[5].label=Fast/RAG - qwen2.5:7b - M4 Mini
backends[5].default-model=qwen2.5:7b

# ── Cold fallbacks (uncomment to re-enable) ───────────────────────────────────
# backends[6].id=macstudio-plan-fallback
# backends[6].url=http://10.0.1.247:11434
# backends[6].role=plan
# backends[6].default-model=qwen3:30b-a3b
# backends[6].label=Planner fallback - qwen3:30b-a3b - M2 Max

# backends[7].id=macpro
# backends[7].url=http://10.0.1.250:11434
# backends[7].role=plan
# backends[7].default-model=llama3.2
# backends[7].label=Planner fallback - Mac Pro (cold spare)

# backends[8].id=mini3
# backends[8].url=http://10.0.1.248:11434
# backends[8].role=code
# backends[8].default-model=qwen2.5-coder:7b
# backends[8].label=Coder fallback - 2018 Mac Mini (cold spare)
```

---

### Phase 5 — Build and deploy

```bash
# On your dev machine
./gradlew bootJar

# Deploy to router (M4 Mini)
scp build/libs/ai-router-*.jar run.sh brian@10.0.1.251:~/
ssh brian@10.0.1.251 './run.sh'
```

---

### Phase 6 — Verification

Run these in order. Each confirms a stage before moving to the next.

**Strong path (most traffic — verify first):**
```bash
curl -s http://10.0.1.251:8080/v1/chat/completions \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer local" \
  -d '{"model":"strong","messages":[{"role":"user","content":"What is the capital of France?"}]}' \
  | python3 -m json.tool | grep content
```
Check the router log — should show `strongModel → qwen3:32b @ http://10.0.1.246:11434`.

**Plan path (thinking mode):**
```bash
curl -s http://10.0.1.251:8080/v1/chat/completions \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer local" \
  -d '{"model":"planner","messages":[{"role":"user","content":"Plan adding pagination to a REST API."}]}' \
  | python3 -m json.tool | grep content
```
Response should be a numbered plan, not prose. Log should confirm `plannerModel → qwen3:32b @ http://10.0.1.246:11434`.

**Code path:**
```bash
curl -s http://10.0.1.251:8080/v1/chat/completions \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer local" \
  -d '{"model":"coder","messages":[{"role":"user","content":"Write a Java method to reverse a string."}]}' \
  | python3 -m json.tool | grep content
```
Log should show `coderModel → qwen2.5-coder:32b @ http://10.0.1.246:11434`.

**Critic path (both in parallel):**
```bash
curl -s -X POST http://10.0.1.251:8080/mcp \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"deep_code_review","arguments":{"code":"public int add(int a, int b) { return a + b; }"}}}'
```
Log should show both critic calls routing to `http://10.0.1.247:11434` with `qwen2.5:32b`.

**Model list sanity check:**
```bash
curl -s http://10.0.1.251:8080/v1/models | python3 -m json.tool | grep '"id"'
```
Should list real Ollama model IDs discovered from each backend (e.g. `qwen3:32b`, `qwen2.5-coder:32b`, `qwen2.5:32b`, `qwen2.5:7b`) plus the routing aliases: `strong`, `planner`, `coder`, `critic`, `review`, `rag`, `fast`, `auto`, `documents`.

---

### Phase 7 — Retire legacy nodes

After the Ultra and M2 Max have run clean for 24–48 hours:

1. Remove or leave commented-out the Mac Pro and 2018 Mini fallback entries from `application.properties`.
2. Power off the 2013 Mac Pro and 2018 Mac Mini.
3. Intel Minis: repurpose for Prometheus + SearXNG per `Intel_Mini_Roles_Design.docx`.
4. Update the cluster topology table in `CLAUDE.md` with the Ultra's actual IP.

---

### Phase 8 — Migrate TEI reranker to a faster host

**Background:** The TEI cross-encoder (`bge-reranker-v2-m3`) currently runs on Intel Mac Mini #1 (10.0.1.252). With real wiki-length chunks (~512 tokens each), the Intel CPU takes ~800–900ms per query-chunk pair — 88–99s total for 20 candidates. This is too slow for interactive use. The ingest pipeline on that host also competes for CPU during bulk ingest runs, making latency worse.

**Target host:** M4 Mac Mini (10.0.1.251) or M2 Max Mac Studio (10.0.1.247). Either has CPU cores fast enough to bring 20-chunk reranking down to 2–4s.

**Steps:**

1. **Stop TEI on Intel Mini #1:**
   ```bash
   ssh brian@10.0.1.252 'cd ~/ingest && docker compose stop tei-reranker'
   ```

2. **Copy the Docker Compose config to the new host** (adjust `<NEW_HOST_IP>` and path as needed):
   ```bash
   scp brian@10.0.1.252:~/ingest/docker-compose.yml /tmp/tei-docker-compose.yml
   scp /tmp/tei-docker-compose.yml brian@<NEW_HOST_IP>:~/docker/tei/docker-compose.yml
   ```

3. **Start TEI on the new host:**
   ```bash
   ssh brian@<NEW_HOST_IP> 'cd ~/docker/tei && docker compose up -d tei-reranker'
   ```

4. **Verify health:**
   ```bash
   curl http://<NEW_HOST_IP>:8090/health
   ```

5. **Update `application.properties` on the router** — change `cluster.reranker.base-url`:
   ```properties
   cluster.reranker.base-url=http://<NEW_HOST_IP>:8090
   ```

6. **Rebuild and redeploy the router**, then confirm reranking latency in the logs drops to 2–5s per 20-chunk batch.

7. **Update `CLAUDE.md`** — TEI reranker host entry in the cluster nodes table.

**Note on maxResults:** Once TEI is on faster hardware, increasing `maxResults` from 20 to 40 becomes viable. This widens the bi-encoder candidate pool, improving recall for queries where the relevant content scores slightly below the top 20 at the bi-encoder stage (e.g. DS9 content being outranked by Lower Decks content for a generic "Star Trek" query). Validate latency at 40 candidates before committing.

---

## Decisions made

| Topic | Decision |
|---|---|
| Primary day-to-day model | `qwen3:32b` Q4_K_M on M1 Ultra (StrongAgent) |
| Planner model | Same — `/think` directive in system message |
| Coder model | `qwen2.5-coder:32b` on M1 Ultra, resident simultaneously (no swap) |
| Critic model | `qwen2.5:32b` on M2 Max (replaces dual 7B on Intel) |
| Exo / memory pooling | **Ruled out.** TB4 precludes RDMA; both 32B models fit on one node |
| Intel Mini disposition | Retire; repurpose for Prometheus + SearXNG (see Intel_Mini_Roles_Design.docx) |
| RAG embedding | M2 Max hosts embedding ingest alongside Critics |
| TEI reranker host | Intel Mini #1 (current); migrate to M4 Mini or M2 Max — see Phase 8 |
| Future consolidation | Deferred — this document covers the M1 Ultra step only |
| Why not qwen3:235b-a22b | Requires ~103 GB at Q3_K_M; exceeds 64 GB at any reasonable quantization |
| Why not qwen2.5:72b | True 72B but previous generation; Qwen3:32b outperforms it on reasoning benchmarks and supports thinking-mode toggle |
