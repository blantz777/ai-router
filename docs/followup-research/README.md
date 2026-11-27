# Follow-ups, rewriting and routing: what other harnesses do, and what we should do (Ai-router#28)

Written 2026-11-26. Sources:

- **Other harnesses:** a read of the current source code of LangChain, LlamaIndex, Open WebUI, Onyx and RAGFlow, with brief looks at Haystack and Azure AI Search, plus their GitHub issues.
- **Our router:** a critical review of its routing and search code.
- **Measurements:** a 20-case multi-turn eval, run on the live cluster against today's router and several rewrite variants (`rewrite.py`; results in `results-*`). The cases and the end-to-end run are now the permanent eval, `scripts/followup-eval/` (`cases.json`, `run.py`).

## Bottom line

1. **Nobody has solved this.** Every harness uses one of three designs:
   - an LLM rewrite of every turn (LangChain, LlamaIndex, RAGFlow, old Open WebUI);
   - several LLM calls whose results are fused (Onyx);
   - letting the chat model write its own search query through a tool call (Open WebUI's current default, LangGraph, LlamaIndex agents).

   Each has documented failures. Our rule-based router is not behind them. It is a different set of trade-offs, with its own bugs.
2. **A small rewrite step and our rules fail on different cases.** Neither wins alone:

   | Variant | Rewrite alone | Rules + rewrite | Median added latency |
   |---|---|---|---|
   | Rules (today, end to end) | 14/20 | n/a | 0 |
   | Raw prompt only | 4/20 | 16/20 | 0 |
   | qwen3.5:4b rewrite | 13/20 | 17/20 | 0.18 s |
   | qwen3.5:4b, query plus alternative names | 14/20 | **18/20** | 0.43 s |
   | qwen3.6:35b rewrite | 15/20 | **18/20** | 0.37 s (27 s when the model isn't loaded) |
   | Apple on-device model | 7/20 | 15/20 | 1.08 s |
   | Apple, query plus alternative names | 3/20 | 14/20 | 1.41 s |

   In the "Rules + rewrite" column:
   - the rules keep deciding the route, and whether to search at all;
   - the search runs on both the rules' text and the rewrite, and a case passes if either finds the right document.

   That's the "never replace the original, add a lane" design that Onyx and Azure use, and its gain shows here.
3. **The rewrite fixes what the rules get wrong:**
   - a new subject that happens to contain a pronoun;
   - elliptical follow-ups ("And what about 27?");
   - relative time ("this week's Java news").
4. **The rules fix what the rewrite gets wrong:**
   - deciding that no search is needed ("How about Python?" after a Java question, "What is Java JPA?" with a thin knowledge base);
   - continuations whose subject is only in the previous answer.
5. **Neither fixes vocabulary mismatch reliably.** "Java version 28" against documents that say "JDK 28" was fixed once (4B with alternative names) and missed by the 35B. That is better solved on the index side.
6. **Apple's on-device model is unsuitable for this.** It adds "Document search for:" prefixes, invents expansions (IDIC became "Identification and Documentation of Individual Contributions"), and is the slowest option.

## What each harness does, critically

**LangChain** (`create_history_aware_retriever`, the deprecated `ConversationalRetrievalChain`, the LangGraph agentic RAG tutorial)
- **What it does:** rewrites every turn after the first with an unbounded history and no validation. It can't decide to skip retrieval.
- **Failures:**
  - greetings rewritten into invented questions (#4076);
  - hallucinated questions on a topic change (#6879);
  - about 1 s added on every turn (#9649).
- **The agentic tutorial:** its grader and rewriter read `messages[0]`, the conversation's first message, so they break on turn 3. Its grade-and-rewrite loop has no cap.
- **Worth copying:**
  - skip the rewrite on the first turn;
  - `rephrase_question=False`, so the answer keeps the user's own words.

**LlamaIndex**
- **CondenseQuestionChatEngine:** answers from the condensed question only. A bad rewrite changes the answer: "leave days" became "sick leave days" (#13051).
- **CondensePlusContextChatEngine:** uses the rewrite for retrieval and reranking only, while the answer sees the original message and the history. **That split is the right design**, and our router already has it: `searchText` is separate from the prompt.
- **What none of its engines do:** gate the rewrite, cap its input, handle a topic change, or skip retrieval (#18504).
- **Agents:** the only mode that can skip retrieval, and with local models they skip tools and hallucinate (#17403, #13726).

**Open WebUI**
- **Query generation now runs only in "legacy" mode.** The default is native tool calling, where the chat model writes the search query itself.
- **The old prompt contradicts itself:** it asks whether a search is needed, then says to search "if there is any chance".
- **Parsing is fragile:** it slices the output between braces, and on failure uses the model's raw text as the query. A content-filter refusal became a retrieval query (#27047).
- **Skip and errors:** retrieval can never be skipped, and errors are swallowed throughout.
- **History:** 6 full turns, too large for a 4K context.

**Onyx**
- **What it does:** the main model writes queries through a tool call. A semantic rephrase and a keyword expansion then run in parallel, and all of them are fused by weighted RRF *with the user's raw message as its own lane*. The rephrase prompt defaults to keeping the question unchanged. Those two ideas are worth copying.
- **Cost:** about 13–16 LLM calls on a turn that searches. Users report 25–100 s per turn with local models (#12846, #16500), and its secondary calls had no timeouts.
- **Relevance gate:** lenient by design, and its "not relevant" verdict appears to be ignored in code. The judges see the raw message, not the resolved one.

**RAGFlow**
- **What it does:** runs a condense-question step on the main model every turn after the first, with the whole unbounded history, and *replaces* the user's question with the result.
- **Keyword step:** pulls words out of the question; it never adds synonyms, so it can't fix vocabulary mismatch.
- **Retrieval scoring:** keyword overlap counts for 70% and the reranker for 30%, with per-batch normalisation, so its threshold has no fixed meaning.
- **Empty retrieval:** stops with a canned apology.
- **Worth copying:** resolve dates in code ("today", "last week"), not in the model.

**Haystack and Azure AI Search**
- **Haystack's `QueryExpander`:** keeps the original query and falls back to it on failure.
- **Azure:** retrieves with the original plus the rewrites, and warns that rewrites drop exact terms.

## Our code, critically

The full findings are in the review. The most important:

1. **The pronoun follow-up rule is too broad, and the new-subject check never sees it.**
   - "Describe the changes in Java 28 and how it affects records" after IDIC is searched as IDIC.
   - "Is it going to rain in Boston tomorrow?" also searches IDIC; only a tool match saves it.
   - In the eval, "Tell me about the Kessel Run and who holds its record" after IDIC was answered from IDIC.
2. **The probe and the reranker use unrelated scales.** A vector probe of 0.65 counts as a match, then the reranker keeps 0 of 20. `NoDocuments` then runs the same search and rerank again inside StrongAgent.
3. **Joining reaches back one question only:**
   - "What is IDIC?", then "what does its symbol look like?", then "who created it?" ends up searching about the symbol question;
   - the IDIC page then reranks at 0.12.
4. **Extra words in the search text reduce matches:**
   - skill instructions and remembered facts end up in it;
   - earlier turns keep their "speak the response";
   - the rerank damage is measured: 0.685 dropped to 0.042 for one prompt.
5. **The 2026-11-26 fixes have their own holes:**
   - **`NoDocuments`** also fires for an explicit `rag` request, and the non-streaming path writes a whole answer, then throws it away.
   - **`namesNewSubject`:**
     - wrongly treats "Ok, Now give me more details" (the capitalised "Now") and "step 2" as new subjects;
     - is never reached for prompts under 30 characters, so the "How about Python?" example in its own documentation is dead code.
   - **`SpokenAsk`** mangles "How do screen readers read text aloud?" into "How do screen readers".
6. **The semantic router is mostly inert:** 2 confident decisions out of 31 in the logs. Its route examples contradict each other ("What does NASA stand for?" is probe, "What does EST stand for?" is fast).
7. **Keyword substrings have no word boundaries:**
   - "What's wrong with my sourdough starter?" goes to code review;
   - "the architecture of the Enterprise-D" goes to plan.
8. **The existing routing eval doesn't test this area:** it is sessionless, its probe is stubbed as perfect, and it never touches follow-ups, the reranker or `NoDocuments`.

## What we learn

1. **Use the rewrite for retrieval only; the answering model gets the user's words.** Our structure already does this. Keep it.
2. **Never replace the original; add a lane.** Search with both the rules' search text and the rewrite, and let the reranker pick (best score or RRF). That's the 18/20 row. Every design that replaced the original (RAGFlow, LlamaIndex's condense engine, LangChain's default) has issue reports where the rewrite changed what was asked.
3. **Keep "route and skip" deterministic; don't hand it to a 4B model or the chat model.**
   - Our rules are right on every no-search case in the eval. The 4B model invented queries for two of them.
   - The tool-call designs have documented misses with local models: LlamaIndex #17403 and Onyx #9303. Our own gpt-oss:120b also skipped `web_search` on a current-release question today.
4. **Run the rewrite whenever there is history; a regex should not decide it.** At 0.18 s on the 4B model (warm), latency is not the constraint the other projects faced with big models. Our pronoun regex is itself the biggest source of errors. Make the condition "the conversation has history and the route isn't a tool or confirmation", and run the rewrite in parallel with the classifier and probe.
5. **Guard it like any other input:**
   - one line of plain output, at most about 3× the prompt's length;
   - reject prefixes, refusals and empty output;
   - a hard timeout of about 1 s, falling back to the rules' text;
   - last 3 exchanges, with answers clipped and Sources/citations stripped;
   - `think: false`, temperature 0;
   - log the original and the rewrite side by side.

   Open WebUI's and Onyx's issue trackers are mostly about missing guards.
6. **Treat vocabulary mismatch as an index problem first.** Neither the rules nor a 4B rewrite reliably turns "Java version 28" into "JDK 28".
   - **Index side:** add the aliases at ingest, so chunks that say "JDK 28" also carry "Java 28". That fits the overnight chunk enrichment (cluster-build#18).
   - **Query side:** a small, tested alias table, plus the "alternative names" output of the rewrite.
7. **Have one relevance gate.** A vector-score probe ahead of a reranker with its own threshold produces "probe says yes, reranker says no" and double searches. Probe with the reranker, or calibrate one threshold against the other.
8. **Resolve dates in code:** "this week", "last month" become absolute dates before searching or rewriting, as RAGFlow does.
9. **Apple's on-device model is not a rewrite engine.** Use the 4B (or the 35B when it is already loaded).
10. **Measure first:** this eval is small (20 cases I wrote, one prompt, run once). Grow it from real Spock conversations to 60+ cases, with a held-out split, before trusting any one number.

## Recommended next steps

1. **Fix the review's policy bugs, independent of any rewrite:**
   - `NoDocuments` respects an explicit `rag` request and doesn't search twice;
   - narrower `SpokenAsk`;
   - word boundaries in the keyword rules;
   - clean up the contradictory route examples;
   - strip `SpokenAsk` and code from earlier turns' questions.
2. **Prototype the rewrite behind `cluster.routing.condense` (off by default):**
   - run it on the 4B whenever there is history, in parallel with the classifier;
   - use it for search only, as a second lane next to today's search text;
   - add the guards above;
   - log both texts.
3. **Make the eval permanent and part of the router's checks.** Grow it from logs, and include the real probe and reranker.
4. **Add vocabulary aliases at ingest**, in cluster-build#18's enrichment, and add a small query-side alias table.
5. **Use one relevance gate:** probe with the reranker, or calibrate the probe against it.

## Caveats

- **The two scoring methods differ:**
  - the rules baseline is end to end, scored by the answer's Sources line;
  - the rewrite variants are scored by whether the right document reranks at 0.7 or above in the top 5.
- **"Rules + rewrite" is an upper bound:** it assumes the two lanes are combined perfectly.
- **"copilot" fails everywhere:** the history never names Han Solo, so it's arguably unanswerable.
- **"surak-born" is a weak case:** the knowledge base has no birth date.
- **The prompt was written once, not tuned,** and the GitHub issue searches hit rate limits, so the issue lists aren't exhaustive.
