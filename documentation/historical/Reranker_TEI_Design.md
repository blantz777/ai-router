# RAG Reranker — Text Embeddings Inference (TEI) + bge-reranker-v2-m3

**Status:** Design — pending implementation  
**Depends on:** Intel Mac Mini #1 (10.0.1.252), Docker, Ai-router RAG pipeline  
**Related:** `Document_Ingestion_Pipeline_Design.md`, `cluster-m2-ultra-consolidation.md`

---

## 1. Problem

The router's current RAG pipeline uses a **bi-encoder** (AllMiniLmL6V2) to retrieve candidate
chunks from Qdrant. Each query and each chunk are embedded independently, and candidates are
ranked by cosine similarity. This approach has two known failure modes visible in production:

1. **False positives from a homogeneous collection** — when the collection is dominated by a
   single topic (e.g., Star Trek + Star Wars), almost any unrelated query retrieves content from
   that topic because there is nothing else to return and the cosine scores are only relative to
   each other. "Flash" (the TV series) retrieves Star Wars chunks. The similarity threshold is
   a blunt instrument here because all candidates compress into a narrow score band.

2. **Session contamination** — once wrong context is injected into an agent's session memory,
   subsequent queries in the same session retrieve more content from the same wrong topic,
   compounding the initial error.

A **cross-encoder reranker** solves both problems. Unlike a bi-encoder, a cross-encoder sees
the full query **and** each candidate chunk together in a single pass. It scores the pair on
relevance, not on how close two independent embeddings are. A query about the Flash TV series
paired with a Star Wars chunk produces a near-zero relevance score; with a cutoff, that chunk
is dropped entirely and nothing is injected.

---

## 2. Architecture

```
Query (current message only)
    │
    ▼
AllMiniLmL6V2 (ONNX, embedded in router JAR)
    │ query embedding
    ▼
Qdrant gRPC search (QdrantDirectRetriever)
    │ top-20 candidates
    ▼
TeiScoringModel  ──POST /rerank──▶  TEI on Mini #1 (10.0.1.252:8090)
    │                                bge-reranker-v2-m3 (cross-encoder)
    │ scored pairs
    ▼
ReRankingContentAggregator
    │ filter: score < minScore → drop
    ▼
Inject surviving chunks into agent prompt
(inject nothing if all chunks dropped — model answers from weights)
```

**Key property:** when no chunk survives the reranker cutoff, the agent receives no RAG context
at all. This is the correct behaviour when the collection has nothing relevant — the model
answers from its own weights without poisoned context.

---

## 3. TEI Service on Intel Mini #1

### 3.1 docker-compose.yml

Place in `~/ingest/` alongside the existing services on Mini #1.

```yaml
services:
  tei-reranker:
    image: ghcr.io/huggingface/text-embeddings-inference:cpu-1.6
    container_name: tei-reranker
    ports:
      - "8090:80"
    volumes:
      - tei-models:/data
    command: >
      --model-id BAAI/bge-reranker-v2-m3
      --port 80
      --max-batch-tokens 16384
    restart: unless-stopped
    healthcheck:
      test: ["CMD", "curl", "-f", "http://localhost:80/health"]
      interval: 30s
      timeout: 10s
      retries: 3

volumes:
  tei-models:
```

```bash
# Start
docker compose up -d tei-reranker

# Verify (first start downloads the model — ~550 MB)
curl http://10.0.1.252:8090/health

# Test rerank endpoint
curl -s http://10.0.1.252:8090/rerank \
  -H "Content-Type: application/json" \
  -d '{"query":"Flash TV series cast and seasons","texts":["Star Wars Clone Wars episode","The Flash is a superhero TV series starring Grant Gustin"],"truncate":true}' \
  | jq .
# Expected: Flash text scores ~0.9+, Star Wars text scores ~0.02
```

### 3.2 Performance on Intel Mac Mini (CPU)

`bge-reranker-v2-m3` is a 568 M-parameter cross-encoder. On Intel CPU:

| Batch size | Latency (idle) | Latency (under ingest load) |
|---|---|---|
| 5 chunks | ~100 ms | — |
| 20 chunks | ~800–900 ms/pair → **88–99s total** | up to 37s+ |

**Note:** Initial design estimates (250 ms for 20 chunks) were based on lighter wiki chunks.
Real production wiki chunks average ~512 tokens each — the Intel CPU takes ~800–900ms per
query-chunk pair, producing 88–99s end-to-end reranking at idle. Under concurrent ingest CPU
load it improves slightly (ingest pipeline pauses briefly) but is still too slow for interactive
use. **Phase 8** of `cluster-m2-ultra-consolidation.md` tracks migration of TEI to the M4 Mini
or M2 Max (target: 2–4s for 20 chunks).

**Temporary workaround:** `TeiScoringModel` request timeout is set to 120s while TEI runs on
Intel Mini #1. Reduce to ~10s after Phase 8 migration.

---

## 4. TEI HTTP API

TEI exposes a simple JSON API. No authentication needed on the LAN.

```
POST http://10.0.1.252:8090/rerank
Content-Type: application/json

{
  "query": "Flash TV series cast and seasons",
  "texts": ["chunk text 1", "chunk text 2", ...],
  "truncate": true
}

Response:
[
  { "index": 0, "score": 0.021 },   ← Star Wars chunk — below cutoff, dropped
  { "index": 1, "score": 0.934 }    ← Flash chunk — survives
]
```

Scores are in [0.0, 1.0]. Unlike Qdrant's gRPC cosine scores (which run ~30% low), TEI
reranker scores are true relevance probabilities and do not need calibration adjustment.

---

## 5. Router Implementation

### 5.1 New class: `TeiScoringModel`

```
src/main/java/net/blantz/airouter/rag/TeiScoringModel.java
```

Implements LangChain4j's `ScoringModel`. Calls the TEI `/rerank` endpoint and returns scores
in the same order as the input segments.

```java
@Component
public class TeiScoringModel implements ScoringModel {

    private final String baseUrl;
    private final HttpClient httpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .build();

    public TeiScoringModel(@Value("${cluster.reranker.base-url}") String baseUrl) {
        this.baseUrl = baseUrl;
    }

    @Override
    public Response<List<Double>> scoreAll(List<TextSegment> segments, String query) {
        List<String> texts = segments.stream()
            .map(TextSegment::text)
            .toList();

        String body = buildRequestBody(query, texts);   // JSON serialization

        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl + "/rerank"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .timeout(Duration.ofSeconds(30))
            .build();

        HttpResponse<String> response = httpClient.send(request,
            HttpResponse.BodyHandlers.ofString());

        return Response.from(parseScores(response.body(), segments.size()));
    }
}
```

### 5.2 `RetrievalAugmentor` wiring

Replace the per-agent bare `ContentRetriever` injection with a `RetrievalAugmentor` that adds
the reranking step. In `ClusterConfig.java` (or wherever agents are wired):

```java
@Bean
public RetrievalAugmentor strongAgentAugmentor(
        QdrantDirectRetriever generalRetriever,
        TeiScoringModel scoringModel,
        @Value("${cluster.reranker.min-score}") double minScore,
        @Value("${cluster.reranker.enabled}") boolean rerankerEnabled) {

    DefaultRetrievalAugmentor.Builder builder = DefaultRetrievalAugmentor.builder()
        .contentRetriever(generalRetriever);

    if (rerankerEnabled) {
        builder.contentAggregator(ReRankingContentAggregator.builder()
            .scoringModel(scoringModel)
            .minScore(minScore)
            .build());
    }

    return builder.build();
}
```

The `rerankerEnabled` flag allows bypassing reranking at deploy time (e.g., during initial
testing, or if Mini #1 is down) without a code change.

### 5.3 Query-only retrieval embedding

**Separate fix** that cuts the session contamination path independently of the reranker.

Currently, the `ContentRetriever` builds its retrieval query from the full conversation context
passed by LangChain4j (which includes session history). Change this to embed **only the
current user message** for retrieval:

Override the `QueryTransformer` in the `RetrievalAugmentor`:

```java
builder.queryTransformer(query ->
    List.of(Query.from(query.metadata().userMessage().singleText())));
```

This ensures that a prior message about Star Wars doesn't influence what Qdrant returns for a
subsequent unrelated query in the same session.

---

## 6. Configuration

### 6.1 `application.properties` additions (Ai-router)

```properties
# ── Reranker (TEI on Intel Mini #1) ──────────────────────────────────────────
cluster.reranker.base-url=http://10.0.1.252:8090
cluster.reranker.min-score=0.7
cluster.reranker.enabled=true

# ── Increase initial Qdrant candidate count to give reranker more to work with
# (was 5 for most agents — raise to 20 so the reranker has headroom to find
# the 1-3 truly relevant chunks among more candidates)
retriever.general.max-results=20
retriever.planner.max-results=20
retriever.coder.max-results=20
retriever.rag.max-results=20
```

### 6.2 Threshold guidance

| Reranker score | Meaning |
|---|---|
| 0.8 – 1.0 | Strong match — clearly relevant |
| 0.5 – 0.8 | Moderate match — inject with confidence |
| 0.2 – 0.5 | Weak match — likely tangential |
| 0.0 – 0.2 | Not relevant — drop |

Current setting is `min-score=0.7`, raised from 0.5 after observing Star Trek DS9 queries
returning Lower Decks chunks (bi-encoder false positives that scored 0.5–0.6 at the reranker).
If relevant chunks are being dropped for narrow/technical queries, lower toward `0.5`. The
0.7 threshold is appropriate for large wiki-sourced collections where off-topic content is
plentiful.

---

## 7. Agents Affected

| Agent | Current retriever | Reranker added |
|---|---|---|
| StrongAgent | `generalRetriever` (minScore=0.25) | Yes — this was the source of the Arrow/Flash false positives |
| FastAgent | `generalRetriever` (minScore=0.25) | Yes |
| PlannerAgent | `plannerRetriever` (minScore=0.40) | Yes |
| CoderAgent | `coderRetriever` (minScore=0.40) | Yes |
| RagAgent | `ragRetriever` (minScore=0.30) | Yes |

The Qdrant-side `minScore` thresholds remain in place as a cheap pre-filter. The reranker
adds a second, more accurate filter on the smaller candidate set that survives the Qdrant pass.

---

## 8. Deployment Steps

1. Copy `docker-compose.yml` to `~/ingest/` on Mini #1
2. `docker compose up -d tei-reranker` — first start downloads bge-reranker-v2-m3 (~550 MB)
3. Verify: `curl http://10.0.1.252:8090/health` → `{"status":"ok"}`
4. Test the rerank endpoint (see section 3.1)
5. Add `TeiScoringModel.java` to the router
6. Wire `ReRankingContentAggregator` into each agent's `RetrievalAugmentor`
7. Add the query-only `QueryTransformer`
8. Add properties to `application.properties`
9. Deploy and test with the Flash / Arrow queries that triggered the issue

---

## 9. Considerations

- **Cold start** — TEI loads bge-reranker-v2-m3 into memory on startup (~1.5 GB RAM). It
  should be started before the router needs it. The `cluster.reranker.enabled=false` fallback
  means a TEI outage degrades RAG quality but does not break the router.
- **Latency budget** — 200–300 ms reranking adds to RAG query time. Acceptable for chat;
  monitor if it becomes noticeable.
- **Correct behaviour when nothing matches** — if all 20 Qdrant candidates score below
  `min-score`, no context is injected. The model answers from weights. This is intentional
  and produces better results than injecting wrong-topic content, as demonstrated by the
  Arrow/Flash session.
- **Collection growth** — as the Qdrant collection diversifies beyond Star Trek/Star Wars,
  the bi-encoder retrieval will improve on its own. The reranker is a permanent quality layer,
  not a workaround for collection imbalance.
