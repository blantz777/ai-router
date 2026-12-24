# Chat memory and durable memory

Reference for the router, moved out of `CLAUDE.md` (Ai-router#46). A section named in quotes
that isn't in this file is found through the table "Reference by topic" in `CLAUDE.md`.

## Chat memory

Each agent holds per-session history in `SessionMemoryStore` (30-minute idle eviction):

| Client       | Session ID source                          |
|--------------|--------------------------------------------|
| OpenWebUI    | `id` field in the OpenAI request body      |
| Claude Code  | its own session id (`X-Claude-Code-Session-Id`, or `metadata.user_id`); without one, SHA-256 of API key (or IP) + hour bucket |
| React app    | `X-Session-Id` request header              |
| Other OpenAI clients (Spock, Continue.dev) | `openai:` + SHA-256 of client IP + the conversation's first user message |
| Ollama clients (OpenWebUI without an id, Ollama CLI, Reins) | `ollama:` + SHA-256 of client IP + the conversation's first user message; the bare IP only when there is no user message |
| Gemini clients | `X-Session-Id`, else `gemini:` + SHA-256 of client IP + the first user message, else the IP |

Since Ai-router#18 (2026-11-22) no client is keyed by its machine alone when it sends a
conversation, so two windows on one machine keep apart their memory and their held tool calls
(`PendingToolCallStore`, keyed by session). A project scope (`ProjectScope`) is counted per
request, so one request of a session ending doesn't clear another's.

OpenAI clients that send no session id resend the whole conversation every turn, so the first user
message identifies the conversation (`SessionIdExtractor.fromConversation`). The live fast stream
also sends Ollama the earlier turns from the request body, not only the current prompt.

All agents' memory providers write to the one `SessionMemoryStore` under the bare session id, so
the agents share a single history per session. When an OpenAI or Ollama request carries earlier
turns, the protocol service hands them to `ClusterService.useClientHistory`
(`ConversationMemoryService`), which replaces that history with the client's copy (last 40
messages; only user/assistant text turns) before routing. RAG, brainiac and the other routes then
see the same conversation as the fast stream, including turns the fast stream answered (it writes
nothing to memory itself). The first turn of a conversation with a derived session hands over an
empty history, which clears the session: a new conversation that opens with the same message
would otherwise inherit the old one's memory.

**Follow-ups route with the previous question** (`classifier/FollowUp`). A prompt of up to 120
characters that refers back ("it", "its", "that", "this", "they", "he", "his", "she", …) is joined
to the session's previous user question for the `auto` classifier, the RAG probe, RAG/strong
retrieval and a `web_search` query. So is a prompt that matches no routing signal at all
(`PromptClassifier.isFallback`, e.g. "provide me a more detailed contents of the course"), which
in a conversation is usually a continuation. If the joined text still matches no signal, it is
probed: a knowledge-base match goes to `rag`, anything else stays on the `brainiac` default.
For the probe and the knowledge-base search (not the classifier or web search), the joined text
also carries the first sentence of the previous answer (`FollowUp.withPreviousExchange`, ≤200
chars), which often names the subject the question didn't. The `RouteDecision` passes it to
`RagAgent`/`StrongAgent` as the `searchText` `InvocationParameters` entry
(`FollowUp.SEARCH_TEXT`), which `QdrantDirectRetriever` searches and reranks with; without it the
retriever joins pronoun follow-ups itself from the query's chat memory. Tool detection still looks
at the prompt alone, and the model answering gets the prompt as typed plus the history.

**A second search lane: the rewrite** (Ai-router#28, `service/SearchRewriter`,
`cluster.routing.condense.*` in `application.properties`, off by default). For a request with a
session and an earlier question, no tool match, and a route that may search (`auto`, `rag`,
`brainiac`, `plan`), `RouteResolver.resolve` attaches a `SearchRewrite`: the fast model, at
`interactive` in its gate, temperature 0, turns the last 3 exchanges (answers clipped to 300
characters, Sources lines removed) and the typed message into one standalone search query, with
the research's prompt. It starts only when something needs it: `classified` starts it in parallel
with the RAG probe for a searching category, and `RouteDecision.searchParams` waits for it; the
live fast stream and the tool routes never call the model. It never waits past
`cluster.routing.condense.timeout` (1 s) from its start. Guards (`SearchRewriter.accept`): the
first line only, list marker and quotes removed; `NONE`, empty, a "Search query:"/"Here is"
prefix, a refusal, more than 3× the message (at least 120 characters), or the message itself
again mean no second lane. The rules still decide the route and whether to search: the probe tries
the rules' text first and the rewrite only when that misses, and `QdrantDirectRetriever` searches
the rewrite (`FollowUp.SEARCH_REWRITE`) beside the rules' search text, reranks each lane against
its own query, keeps a shared chunk's better score, and applies the gate (best of both lanes),
reranker bar and cap as for one lane. Logs `Rewrite: '<typed>' → '<query>' (N ms)`.
**Search aliases** (`classifier/SearchAliases`, Ai-router#28): the rules' search text, the probe's
text and the rewrite get the documents' name for what they name appended, once: "Java 28" / "Java
version 28" / "Java SE 28" also as "(JDK 28)", the InfoQ articles' word. The user's words stay;
the reranker scored "…changes in Java version 28" 0.269 against the JDK 28 articles and 0.835
with "(JDK 28)" (the bar is 0.7). Add an entry only with a measured case.
**The follow-up eval** (`scripts/followup-eval/run.py`, cases in `cases.json` there; research in
`docs/followup-research/`): 20 multi-turn cases through the running router, scored by the answer's
Sources line, exit 1 below `--min` (15, the rules' score on 2026-11-26). Run it on defiant after
a routing change.

Memory limits (`memory.properties`): Planner, Coder, RAG and Strong use `TokenWindowChatMemory`
at 8 192 tokens (`memory.token-limit.planner` / `.coder` / `.default`); Critics use 3 072
(`memory.token-limit.critic`); FastAgent uses `MessageWindowChatMemory` (40 messages,
`memory.message-limit.fast`). Idle eviction is `memory.session-timeout-minutes` (30). At most
`memory.max-sessions` (2,000) sessions are kept at once: past it the ones used longest ago go first
(Ai-router#43), so a client that opens a session with every request can't fill the heap inside the
idle timeout.

**Rolling summary of lost turns** (Ai-router#21, `memory/ConversationSummaries`). A conversation
loses turns in three places: a shared window drops its oldest (`SummarizingMemoryStore`, the
store view the planner, coder, RAG, strong and fast windows use; not the critics), the client
history beyond memory's 40 messages (`useClientHistory`), and the turns the live fast stream's
`trim` leaves out. Each goes to `ConversationSummaries.fold`, which asks the fast model, in the
background on one `conversation-summary` thread at `background` priority in the fast node's gate,
to fold them into the session's summary (at most `memory.summary.max-words`, 200). Each user or
assistant turn is folded once however often it is dropped again (clients resend the whole
conversation every turn); a failed call forgets the batch so the next drop retries. The summary
joins the system message after `ConversationSummaries.MARKER` ("Summary of the earlier
conversation …"): the agents read it through the view, which counts it in the window and strips
it again before storing, and the fast stream adds it to its own system message. A request never
waits for it, so the turn that first overflows goes without. It is forgotten with the session's
memory (delete or idle eviction, `SessionMemoryStore.setOnRemove`). Settings `memory.summary.*`
in `memory.properties`; `enabled=false` removes the bean. Logs `Summary: session=… folded N
turn(s)`.

## Durable memory (Ai-router#15)

Facts the user asks the router to remember, kept across restarts and sessions (session memory is
in RAM and goes after 30 idle minutes). `memory/DurableMemory`, settings `memory.durable.*` in
`memory.properties`; `enabled=false` removes it.

- **Writing, only when asked:** a message starting with "remember" ("remember that I deploy with
  deploy.sh", "please remember: …") stores the rest; "forget …" removes the closest fact (the text
  contained in it, else AllMiniLM similarity ≥ `forget-min-score` 0.6); "what do you remember?"
  lists them. `ClusterService.answer` answers these without a model (route `memory` in the trace)
  and records the exchange in session memory; native tool calling and side requests never see them.
  Nothing is extracted from conversations on its own.
- **Reading:** `CategoryRouter.withSkills` appends, after any skill, a `<memory>` block with up to
  `max-injected` (3) facts whose similarity to the prompt is at least `min-score` (0.45), fenced
  as notes, not instructions; it applies to every route that takes skills: the category routes,
  the fast and default routes (`fast`, `fastOrStrong`, which skipped skills before) and the live
  fast stream.
- **Storage:** `~/ai-env/router/memory/facts.json` (id, text, created), written atomically, read
  at startup; at most `max-facts` (500, the oldest go), each at most `max-chars` (500). One store
  for every client: only the user signs in, on the LAN or from outside (see "Outside access").
- **Page:** `/memory` (`static/memory.html`) lists, adds and deletes facts through
  `/api/memory/facts` (GET, POST `{"text"}`, DELETE `/{id}`), which answers the router's own host and
  Spock's (`CodeSearchAccess`'s rule) and 403 to others.
