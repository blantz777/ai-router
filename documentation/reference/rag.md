# RAG, code search, autocomplete and embeddings

Reference for the router, moved out of `CLAUDE.md` (Ai-router#46). A section named in quotes
that isn't in this file is found through the table "Reference by topic" in `CLAUDE.md`.

## RAG pipeline

The Qdrant contract shared with ingest-watcher (payload keys, collection settings, embedding
model, payload decoding, search and the startup collection check) lives in `~/git/ai/rag-common`
(`net.blantz:rag-common`); `QdrantDirectRetriever`, `RagProbe` and `QdrantCollectionCheck` delegate
to it, so change the contract there, not here.

The retrieval pipeline has two stages:

**Stage 1 — Bi-encoder (Qdrant):** `QdrantDirectRetriever` embeds the current user message with
`AllMiniLmL6V2EmbeddingModel` (384-dim cosine) and fetches the top-`maxResults` candidates from
Qdrant that exceed `minScore`. `QdrantDirectRetriever` (`rag/`) reads Qdrant's own scores and
the payload over the gRPC client (rag-common's `QdrantSearcher`) instead of LangChain4j's
`QdrantEmbeddingStore`, whose search needed the vectors back for its own scoring. The retrievers
are built in `wiring/RagBeans`, which builds the reranker client once for all of them.

**Stage 2 — Cross-encoder reranker:** `TeiScoringModel` (`net.blantz.airouter.rag`) calls
`POST /rerank` on the `reranker` service (`../reranker`, `bge-reranker-v2-m3`, TEI-compatible API)
at `cluster.reranker.url`. The cross-encoder sees the full query + each chunk together, producing
true relevance probabilities in [0, 1]. Any chunk scoring below `cluster.reranker.min-score` (0.7
in `rag.properties`) is dropped before the agent sees it. The reranker reads a chunk's document
summary (ingest-watcher's `summary`, one sentence) on a line before the chunk, where it has one
(ingest-watcher#5, `QdrantDirectRetriever.withSummary`; on the golden set's documentation questions
R@1 0.67 → 0.74, MRR 0.79 → 0.83). When all chunks are dropped, the
agent receives no RAG context (RagAgent gets the `NO_MATCHING_DOCUMENTS` line instead).
When the reranker itself fails (an error, or no answer within `cluster.reranker.timeout`, 10 s),
the chunks keep Qdrant's order and the top `max-survivors` go through, counted as
`airouter.reranker.failures` (Ai-router#12); code search keeps its vector order the same way.

This two-stage approach fixes bi-encoder false positives (e.g. "Flash TV series" retrieving Star
Wars chunks from a Star Trek/Star Wars-dominated collection) by adding a second filter that scores
query-chunk pairs jointly.

Tuned via `retriever.*` (`rag.properties`) and `cluster.reranker.*`
(`rag.properties`):

| Agent | Retriever | Qdrant minScore | maxResults | Reranker minScore |
|-------|-----------|-----------------|------------|-------------------|
| PlannerAgent | plannerRetriever | 0.40 (gate 0.5) | 20 | 0.7 |
| CoderAgent   | coderRetriever   | 0.40 | 20 | 0.7 |
| RagAgent     | ragRetriever     | 0.30 | 20 | 0.7 |
| StrongAgent / FastAgent | generalRetriever | 0.40 (gate 0.5) | 20 | 0.7 |

`maxResults` is 20 to give the reranker enough candidates to find the 1–3 truly relevant chunks.

**RAG in chat (Ai-router#23, 2026-11-22):**
- **Probe gate** (`retriever.planner.gate-min-score`, `retriever.general.gate-min-score`, 0.5;
  0 = off): when the best Qdrant score is below it, the planner's and StrongAgent's retrievers add
  no document and don't ask the reranker (log: "best score … below the gate"). Measured on the
  golden knowledge-base questions (best scores 0.507 and up, median 0.715) and off-topic prompts
  (coding, math, networking: 0.37–0.43; some chit-chat still scores 0.64–0.74, which the reranker
  then drops). `ragRetriever` has no gate: the RAG route always retrieves.
- **Source filter:** a chat request's `metadata.rag_sources` (an array, or one comma-separated
  string, of `source` names such as `baeldung`, `memory-alpha`) limits every knowledge-base
  retriever to those sources while it runs (`rag/RagScope`, a `config/SessionScope` like
  `ProjectScope`, set and cleared in `ClusterService.chat`; rag-common's
  `QdrantSearcher.search(…, sources)` filters on the `source` keyword index). Named sources lift
  the gate. The RAG probe (`auto` routing) still searches every source.
- **Citations:** a RAG answer ends with `**Sources:**` and the documents its chunks came from
  (`rag/RagSources`): best first, one per document, at most 5; a document is its file name without
  extension (an `index.*` page its folder, an RSS feed file its source), with its source in
  brackets, or a link for an RSS item. `RagAgent.answer` returns a `Result` with the retrieved
  contents; streamed, `RagRouteHandler` collects them from `TokenStream.onRetrieved` and sends the
  line after the answer. Session memory keeps the answer without it. The model itself still
  doesn't cite (its system message). A local brainiac (StrongAgent) answer gets the same line from
  the chunks it retrieved (`StrongAnswerService`, whole or streamed; Ai-router#28).

**Reranker service** (`bge-reranker-v2-m3`):
- Runs as the launchd login agent `net.blantz.reranker` on defiant, on its GPU (`--device mps`) —
  see `../reranker/README.md`; restart with `../reranker/restart.sh`.
- Health: `/usr/bin/curl http://defiant.blantz.net:8090/health`
- Config: `cluster.reranker.*` in `rag.properties`; `cluster.reranker.enabled=false` bypasses
  reranking without a code change
- Original design doc: `documentation/historical/Reranker_TEI_Design.md`

Qdrant runs on the NAS (`cluster.qdrant.host`, gRPC port `cluster.qdrant.grpc-port` = 6334 —
**not** 6333 which is REST). Connection settings and the API key are in `rag.properties`.
The router searches the alias `documents` (`qdrant.collection`; rag-common#1, since 2026-11-22),
which names the live collection (ingest-watcher's `qdrant.collection`, which creates and fills it; 384-dim
cosine vectors for AllMiniLmL6V2). A collection filled with another embedding model takes over by
moving the alias (`cluster-build/ops/qdrant/alias.py`); the startup check logs which collection the
alias names.

## Code search

Semantic search over the user's own repos (package `net.blantz.airouter.code`, settings
`cluster.code-search.*`; `enabled=false` removes every bean below).

- **Index** (`CodeIndexer`): each root in `roots` (default `~/git/ai`) is a git repo or a folder of
  repos (`CodeRepos`). Files come from `git ls-files --cached`: tracked files only, so changes to
  tracked files are searchable before commit but untracked scratch isn't (Ai-router#24); `exclude-dirs` (build output, `node_modules`, `golden`, …),
  files over `max-file-bytes` and binaries are skipped. Runs `initial-delay` after startup, then
  every `sweep-interval`, and on `POST /api/code/index` (cluster-build's post-commit hook); one at
  a time on the `code-indexer` thread. A file is re-embedded only when its content, its summary
  (a `ua` graph: the whole graph's version) or `CodeIndexer.CHUNKER_VERSION` changes (`doc_hash`); deleted files and
  repos are dropped. A changed file's new points are written before its old ones are deleted.
  A full first run of `~/git/ai` is ~5,400 chunks, ~20 s of embedding.
- **Chunks** (`CodeChunker`): Java is parsed with JavaParser — one chunk per method/constructor
  (Javadoc included, symbol `Type.method(ParamTypes)`) plus one `type` chunk per class/record/
  enum/interface with its fields (a field declared after the first method gets a `field` chunk);
  `.properties` files aren't indexed (they can hold secrets); Python, JS/TS, shell, Markdown, Gradle, YAML, HTML,
  CSS, SQL and TOML cut at their top-level definitions/headings, packed to 60 lines. Pieces over
  100 lines are split into 60-line windows (10 overlap). Unparseable Java falls back to lines.
- **Graph** (`CodeGraph`; `graph`, cluster-build#26): a chunk is embedded as `repo/path — symbol`,
  summary, code; results carry the file's layer and the files it uses, is used by and is tested by.
  - `local` (default, `LocalGraph`, no model): built from the files each index run reads (~250 ms
    for Ai-router). Summary: the first paragraph of the file's main doc comment (a Java type's
    Javadoc, a Python module docstring, a JS file's or script's leading comment), for every chunk
    of the file. Layer: the Java package below the repo's common prefix, else the directory. Uses:
    Java types named in the file (imports, then its package, then a unique simple name); relative
    JS imports; Python imports of repo modules. A test file's uses make it a test of them. Searches
    before the first run get no graph info.
  - `ua`: the `/understand` graph in `.ua/knowledge-graph.json` (Claude-written summaries, the
    smallest class/function summary overlapping a chunk, else the file's), re-read when it
    changes. `none`: no summaries or related files.
  Summaries are embedded, so changing `graph` needs another collection.
- **Embedder** (`CodeEmbedder`, cluster-build#26): `embedder.url` set (application.properties
  gives it `cluster.reranker.url`) embeds through the reranker service's `/embed`
  (`TeiEmbedder`: Qwen3-Embedding-0.6B, 1024 dims, the question after `embedder.query-prefix`,
  Qwen3's instruction); blank embeds with the router's MiniLM (`CodeSearchBeans`). Another model
  needs another collection.
- **Store** (`CodeIndexStore`): Qdrant collection `code_v3` (Qwen3's vectors with local-graph
  summaries, cosine, created on first run; the earlier `code_v2` has the same vectors with Claude's `.ua`
  summaries, `code_v1` the old MiniLM ones; keyword indexes on `repo`/`path`, bool index on
  `test`). Payload: `text_segment` (code), `repo`, `path`, `language`, `kind`, `symbol`,
  `start_line`, `end_line`, `test`, `summary`, `doc_hash`, `ingested_at`.
- **Keyword index** (`CodeKeywordIndex`, `keyword.enabled`): BM25 (k1 1.2, b 0.75) in memory over
  each chunk's `repo/path — symbol` and code, identifiers split into their words; rebuilt from the
  collection (`CodeIndexStore.chunks`) after an index run that changed something and after the
  first run, so a restart has no keyword lane until the first run (`initial-delay`).
- **Who may search** (`CodeSearchAccess`, Ai-router#24): the router's own host (loopback or one
  of its addresses: Claude Code, scripts) and Spock's host (`cluster.spock.url`). Anyone else
  gets 403 from `/api/code/search`, and a JSON-RPC error (code -32001) for an MCP `tools/call`
  of `search_code`. The MCP server runs tools off the request thread, so `CodeSearchMcpFilter`
  reads a `POST /mcp` body from another host, refuses that call (alone or in a batch) and passes
  everything else on unchanged. `/api/code/status` and `/index` stay open. The working tree only:
  no branch awareness, by decision.
- **Search** (`CodeSearchService`, cluster-build#26): two lanes, each fetching
  `rerank-candidates` (30): the vector search (the question's first 2,000 chars embedded; repo
  filter; test files out by default; `search.min-score` floor) and the keyword search, fused by
  reciprocal rank (k 60); the reranker then reorders the fused list's first 30 (the text it reads:
  symbol, summary, code). A hit's score is the reranker's, else its vector score (0 for a
  keyword-only hit). Then Markdown hits past the first `max-doc-hits` (2) move behind the rest
  (CLAUDE.md sentences matched word for word took #1 in half the searches; `-1`: no cap). The
  question can't be embedded: keyword lane alone; the reranker fails: the fused order. Step 1 measured the arms offline (`evals/experiments/code_search_embedders.py`);
  `evals/experiments/code_search_endtoend.py` runs the same questions through
  `/api/code/search` to compare the whole pipeline. Used by:
  - the **`search_code` MCP tool** (`SearchCodeTool`: `query`, optional `repo`,
    `include_tests`, `limit` ≤ 20; Markdown with location, summary, layer, related files, code);
  - `GET /api/code/search` (JSON hits);
  - **`CodeContextRetriever`** (`CodeSearchService.contextSearch`): the planner (after its
    documents) and coder agents get up to `context.max-results` (4) chunks, no test code, that
    clear a bar: the reranker's score ≥ `context.min-rerank-score` when it scored them, else the
    vector score ≥ `context.min-score` (a keyword-only hit never clears that one). So ordinary
    prompts get no code. A failed search adds nothing.
  - **Project scope** (2026-11-10): a chat request with OpenAI `metadata.project` (Spock sends the
    project's repo) is scoped to that repo while it runs (`ProjectScope`, keyed by session;
    `ClusterService.chat` sets and clears it). `CodeContextRetriever` reads the scope from the
    query's chat memory id (the session id, or `<session>:<suffix>`) and searches only that repo.

## Reference search (ingest-watcher#12)

Search of the declared collection `reference`: the language references and release notes
ingest-watcher mirrors (OpenJDK JEPs and JDK feature lists, Python's What's New and the PEPs,
MDN's JavaScript reference, the finished ECMAScript proposals, react.dev and React's changelog,
Node.js changelogs), embedded there with Qwen3-Embedding-0.6B. Package
`net.blantz.airouter.reference`, settings `cluster.reference-search.*`.

- **Asked for by name only.** The MCP tool `search_reference` (`query`, optional `sources`,
  comma-separated or a list, optional `limit`, 5 by default, 20 at most) and
  `GET /api/reference/search?q=&source=&source=&limit=` for the cluster's own apps. The tool's
  matcher never matches, it is not in `routes.tsv`, and no retriever reads the collection: chat
  does not retrieve from `reference` by itself. To let chat use it later: give `SearchReferenceTool`
  `usage()` `BOTH` so the strong agent may call it (then take the fence out of the tool's own text
  and add its name to `LlmToolAdapter.UNTRUSTED`, or the result is fenced twice), or add a route
  and a retriever over `CollectionSearcher` beside `QdrantDirectRetriever`, with its own probe
  threshold measured on Qwen3's scores (they are not MiniLM's).
- **The declaration is the cluster file's.** `ReferenceSearchService` reads
  `cluster.rag.collections.reference.*` (rag-common's `CollectionSpec.fromSettings`) and the
  sources mapped to it (`cluster.rag.sources.<source>=reference`) from the environment, that is
  from `~/ai-env/cluster/cluster.properties`: the lines ingest-watcher writes by. There is no copy
  in the router's own property files, so a router whose installed cluster file has no declaration
  answers "not declared".
- **A question is embedded as a query** (rag-common's `QueryEmbedder`): the model's instruction
  line (`embedder.query-prefix`, Qwen3's `Instruct: ...\nQuery: `) and then the question, through
  the reranker service's `/embed` (`embedder.url`, by default `cluster.reranker.url`; `TeiEmbedder`
  with no prefix of its own). It is the convention code search (`cluster.code-search.embedder.query-prefix`)
  and bible (`bible.embed-instruction`) follow: the caller puts the prefix on, nothing goes before
  a document. Only the first 2,000 characters of a question are embedded.
- **Search and order.** `CollectionSearcher` searches the alias `reference` (so it follows the
  alias to a later version) for `candidates` (20) hits, with the source filter when sources are
  named; the cross-encoder (`TeiScoringModel`, the one document search uses) reorders them and the
  first `limit` are returned. A passage's score is the reranker's; when the reranker is off or out
  of reach the vector order stands and the result says so (`reranked: false`).
- **Not available, in plain words.** The result names the reason and nothing is searched in its
  place (never `documents`): the collection is not declared, or its declaration is unusable; no
  embedding service is set; Qdrant could not be reached; the collection does not exist yet
  (ingest-watcher creates it); it is empty (nothing ingested yet); the embedding service could not
  be reached, or answers with another vector size than declared. The details go to the log, never
  into the answer. The tool returns one line (`Reference search is not available: <reason>.`); the
  endpoint 503 with `{"available": false, "reason": ...}`. A request without a question or with a
  source that is not one of the collection's is refused (400) with the list of its sources. No
  match in a filled collection is an answer (200, no passages).
- **Untrusted data** (Ai-router#9, #43). The passages were written by others and fetched from the
  web. The tool returns them between the `<<<untrusted` markers with the usual sentence
  (`LlmToolAdapter.mirrored`); the endpoint returns JSON, and a caller that hands a passage to a
  model must treat it the same way.
- **Who may call.** The tool: any MCP client of the router, like the other tools. The endpoint:
  the home network (`HomeNetwork.proxied` refuses a request that came through the reverse proxy,
  which passes only `/v1/` on anyway).

Example, `GET /api/reference/search?q=which+JEP+made+records+final&source=openjdk-jeps&limit=1`:

```json
{"available": true, "reason": "", "collection": "reference", "reranked": true,
 "sources": ["ecmascript-proposals", "jdk-releases", "..."],
 "passages": [{"source": "openjdk-jeps", "path": "openjdk-jeps/jeps-395.html", "link": "",
               "score": 0.97, "vectorScore": 0.69, "text": "JEP 395: Records ..."}]}
```

## Code autocomplete and embeddings

`CompletionService` (a `CompletionBackend`) answers `POST /v1/completions` and Ollama
`/api/generate` with a `suffix` (or `raw: true`): fill-in-the-middle on one model,
`cluster.completion.model` (`cluster.model.complete`, default `qwen3-coder:latest` — a 30B MoE
with ~3B active; ~0.1 s per completion warm) on `cluster.completion.url` (the ultra128 host),
whatever model the client names. The prompt is `cluster.completion.fim-template` (Qwen's
`<|fim_prefix|>{prefix}<|fim_suffix|>{suffix}<|fim_middle|>`) sent with `raw: true`, so it works
for models whose Ollama template lacks FIM (qwen3-coder reports no `insert` capability); a client
sending `raw: true` formats its own prompt. It sends `num_ctx` `cluster.num-ctx.complete` (8192),
`keep_alive` `cluster.completion.keep-alive` (30m — the first completion after an unload waits
~20 s), `cluster.completion.stop` plus the client's stops, and the client's `max_tokens` /
`temperature` or the `cluster.completion.{max-tokens,temperature}` defaults. An editor's cancel
closes the stream, which stops Ollama. `cluster.completion.enabled=false` removes the bean
(`/v1/completions` then answers 404; `/api/generate` always chats).

`EmbeddingService` (an `EmbeddingBackend`) answers `POST /v1/embeddings`, `/api/embed` and
`/api/embeddings` with the in-process `AllMiniLmL6V2EmbeddingModel` bean RAG uses (384-dim,
cosine — the same space as the `documents` collection), whatever model the client names; responses name
`all-minilm-l6-v2`. At most `cluster.embeddings.max-inputs` (512) inputs per request; a blank
input is a 400.
