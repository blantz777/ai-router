# Claude Code as the frontend, the cluster as the backend

**Status:** Phase 1 (Mode A) is built, as of 2026-11-12. Its findings are in section 5. It
includes:

- the `cluster-build/ops/claude-local` launcher;
- brainiac as the native default;
- the prompt's real token count reported to Claude Code;
- Anthropic's "prompt is too long" HTTP 400 (frontend-protocols 3.3.0).

Deployed and checked live on 2026-11-12. Mode B (`claude-local --cluster`, the router's MCP
tools) was built and checked live the same day. Mode C is still design.

**Goal:** Use Claude Code's interface (agent loop, file edits, shell, git, permissions) with the
cluster doing the thinking, either entirely on local models, or with real Claude orchestrating
and local models doing the bulk of the work.

## 1. What was measured

### The task

All runs used the same headless task: `claude -p` in an empty directory, through the router. The
task: write a small Python package (`textstats`), a command-line `__main__`, and `unittest` tests;
run the tests; fix failures until they pass. Every run was then checked independently by running
the tests and the command line again.

| Model (`--model`) | Runs on | Claude Code profile | Total | Model calls | First call | Prompt per call | Result |
|---|---|---|---|---|---|---|---|
| `coder` (`qwen3.8:27b-mlx`, dense) | 64 GB Ultra | default | 469 s | 19 | 220 s | 30–35k | pass (6 tests) |
| `qwen3-coder:latest` (30B MoE) | defiant | default | 186 s | 15 | 61 s | 28–32k | pass (7), plus unrequested files |
| `brainiac` (`gpt-oss:120b`, MoE) | defiant | default | 70 s | 5 | 52 s | 25–26k | pass (3) |
| `brainiac` | defiant | **tuned** | **48 s** | 12 | ~1 s | **3.9–6.2k** | pass (3) |
| `coder` | 64 GB Ultra | **tuned** | 366 s | 27 | 40 s | **4.5–15.7k** | pass (13) |

**The two profiles:**

- **Default:** `claude -p … --model X`, with your normal MCP servers.
- **Tuned:** the default plus `--strict-mcp-config --mcp-config empty.json`,
  `--tools Bash,Read,Write,Edit,Glob,Grep` and `CLAUDE_CODE_MAX_CONTEXT_TOKENS=32768`.

**What it shows:**

- **Every model completed a real edit, run, fix loop.** A local model can drive Claude Code.
- **`gpt-oss:120b` is the best agent model on the cluster:**
  - fastest per call, because it's a mixture of experts on the 128 GB machine;
  - fewest steps, because it was decisive and didn't wander;
  - already loaded, since it is brainiac.
- **`qwen3.8:27b` (coder) is thorough but slow,** about 3× slower to read a prompt on the Ultra than
  the defiant models.
- **`qwen3-coder` is fast but wandered:** it created a README and extra test inputs nobody asked
  for.

### Where the prompt goes

Each request was captured with a stand-in server; token counts are estimated from size.

| Claude Code profile | Tools | Tool definitions | System prompt | Messages | Total |
|---|---|---|---|---|---|
| default (`private-cluster` MCP + all built-ins) | 44 | ~27.3k | ~1.6k | ~3.1k | **~32k** |
| no MCP servers | 28 | ~23.8k | ~1.6k | ~3.1k | ~28.5k |
| no MCP, 6 built-in tools | 6 | ~2.7k | ~1.6k | ~0.3k | **~4.7k** |
| `private-cluster` MCP + 6 built-in tools | 22 | ~6.2k | ~1.6k | ~0.3k | ~8.1k |
| `--bare`, 6 tools | 3 | ~0.8k | ~0.1k | ~0.1k | ~1k |

**What it shows:**

- **Tool definitions are 85% of a default request,** and most of them are Claude Code's own extras
  (Agent, Cron, Task*, Workflow, WebSearch…), which a local coding agent doesn't need.
- **The default profile barely fits.** At ~32k before any work, it fills a 32k window. The default
  `coder` run reached 35k and still worked, because the Ultra's MLX runner doesn't enforce
  `num_ctx`: it reports a 262k window. On `gpt-oss:120b`, which does enforce it, the same session
  would fail as soon as it passed 32k.

### Reusing the prompt prefix

Ollama reuses the work on an unchanged prompt prefix. With `qwen3-coder` at 64k:

- the first turn read 34,600 tokens in 74 s;
- the next turn, same prefix plus one message, took 1.5 s.

That's why later calls in every run took seconds. Claude Code keeps its request prefix stable from
turn to turn: the system prompt and tools come first, and reminders are appended at the end. Its
docs say so, and these runs confirm it. Occasional 40–67 s calls are cache misses (another request
used the model in between, or Claude Code compacted).

### Memory (2026-11-11)

| Node | Loaded | Room |
|---|---|---|
| defiant, 128 GB, Ollama 0.40.16 | `gpt-oss:120b` 64.5 GB at 32k, `qwen3.5:4b` 7.1 GB | ~40 GB free. `qwen3-coder` at **64k** took 25.5 GB and loaded alongside both. |
| Ultra, 64 GB, Ollama **0.34.0** | coder 35.9 GB, planner 26.0 GB, both at 32k | full; no room for a bigger window |
| M2 Max | `qwen3.6:35b-mlx` (critics, vision) | full |

### Claude Code facts that matter here

These come from Claude Code's docs, for CLI 2.1.236. Some need a newer build, noted inline.

- **Context window:**
  - An unrecognized model name (`brainiac`, `coder`) is assumed to have a 200k window, so
    auto-compaction would never fire in time.
  - `CLAUDE_CODE_MAX_CONTEXT_TOKENS` sets the window. It's one value per process. Compaction
    starts below the window, though; see section 5 for the value to use.
  - `CLAUDE_CODE_AUTO_COMPACT_WINDOW` can't go below 100k, so it doesn't help.
  - Claude Code compares the window with the `usage.input_tokens` the API reports. Before phase
    1 the router always reported 0, so compaction never fired on a local model.
- **Request size:**
  - `--tools` limits the built-in tools that are sent.
  - `--strict-mcp-config --mcp-config <file>` limits the MCP servers.
  - `--disallowedTools "mcp__*"` drops all MCP tools.
  - `--system-prompt` / `--append-system-prompt` replace or extend the system prompt.
  - `--allowedTools` only skips permission prompts; it doesn't shrink the request.
- **Sub-agents:**
  - An agent file's `model:` can be any string (`model: brainiac`), sent as written.
  - Before CLI 2.1.251, `CLAUDE_CODE_SUBAGENT_MODEL` overrides it if set.
  - The model name passed to the Agent tool itself accepts only aliases (sonnet, opus, haiku,
    fable).
- **Long MCP tools:**
  - A per-server `"timeout"` in the MCP config, or `MCP_TOOL_TIMEOUT`.
  - `CLAUDE_CODE_MCP_TOOL_IDLE_TIMEOUT` (ms; default 5 min for HTTP servers) aborts a call that
    sends nothing ("sent no response or progress for Ns; aborting").
  - Measured on 2.1.236 (2026-11-12, a stand-in server with a 40 s tool, idle timeout 20 s): SSE
    `: keepalive` comments don't reset it (aborted at 30 s), `notifications/progress` does, and a
    per-server `"timeout"` replaces it (a silent 40 s call finished). Claude Code sends a
    `progressToken` with every `tools/call`.
- **Background model:** `ANTHROPIC_DEFAULT_HAIKU_MODEL` names the model for background jobs such as
  titles and summaries. Point it at `fast`.

## 2. Three ways to run it

### Mode A: local only (works today)

Claude Code points at the router, and one local model does everything. A launcher keeps the
request small and tells Claude Code the true window:

The launcher is `cluster-build/ops/claude-local`; its README section lists its overrides.

```bash
claude-local                                   # brainiac, six tools, no MCP servers
claude-local -p "add a test for Parser and run the build"
```

**Strengths:** private (nothing leaves the LAN), no cost, and fast enough. The tuned `brainiac`
did the task in 48 s.

**Limits:**

- These are local models, not Claude. They're good at bounded jobs: write this module, fix this
  test, add an endpoint, run the build and fix errors.
- They're weaker at long refactors across many files and at recovering from their own dead ends.
- The 32k window means compaction comes sooner than with Claude.

**Router changes that make A better:**

1. **(Done 2026-11-12.) Make `brainiac` the default for native tool calls** (`cluster.tools.native.role=brainiac`), so
   `--model auto` or any Claude name gets the best agent model.
   - **Trade-off:** brainiac's model also serves brainiac chat answers, and the two share its cache
     and its turn.
   - **Alternative:** a separate agent role on defiant; see change 2.
2. **Per-model context windows on the native path** (for example
   `cluster.tools.native.num-ctx[gpt-oss:120b]=65536`), so the agent can have 64k without changing
   chat.
   - **Caveat:** a model loaded at a different `num_ctx` is reloaded, so chat and the agent should
     agree on one window per model.
   - **Memory:** `gpt-oss:120b` at 64k needs a few GB more; defiant has room.
3. **(Done 2026-11-12.) Return Anthropic's own "prompt is too long" error** (HTTP 400, `invalid_request_error`,
   "prompt is too long: N tokens > M maximum") when Ollama refuses an over-long conversation,
   instead of today's custom text inside the stream. Claude Code then compacts and retries by
   itself, a backstop for change 1.
4. **Keep the agent model loaded** (a long `keep_alive`), so the cached prefix survives between
   sessions.
5. **Upgrade Ollama on the 64 GB Ultra** (0.34 → 0.40) for parity with defiant. Its MLX runner
   ignores `num_ctx` today, so the window the router sends there is advisory.

### Mode B: local plus git-agent

This is Mode A with the router's MCP server added back. The local model can then call git-agent for
the heavy jobs: multi-model review, test generation with a build loop, plan-then-code with critics.
It can also call the router's web search, page fetch and code search.

```bash
claude-local --cluster
```

Built 2026-11-12 (section 5): `--cluster` adds `private-cluster` with `"timeout": 3600000`, leaves
out `generate_image`, `get_weather_forecast` and `create_app`, and appends one line to the system
prompt naming this folder's repo and branch. The 13 tools add ~5.3k tokens on brainiac (9.6k
total), not the 3.5k estimated. The per-server timeout alone keeps git-agent's long calls alive;
git-agent progress isn't needed for that.

**When it helps:** "review this package", "add tests for this class", "implement X with a plan and a
review". Those are long, parallel and multi-model, which a single agent loop handles poorly.

**Watch for:** a small local model calling a 30-minute tool by mistake. Keep the per-call
permission prompt on for the git-agent tools rather than allow-listing them.

### Mode C: Claude orchestrates, local models work

Real Claude (Anthropic's API) is the main model, and local models do the bulk work. It can be done
two ways.

**C1: no router change (works today).**

- **Setup:** Claude Code talks to Anthropic directly, as normal, with the router added as the
  `private-cluster` MCP server.
- **How it works:** Claude plans and reads code, then calls git-agent's tools and the router's code
  search for the local work. Claude handles judgement and integration; the cluster handles volume,
  such as reviews, test generation and long generation runs.
- **Privacy:** code still goes to Anthropic, for whatever Claude reads.
- **One addition worth making:** an MCP tool that runs a local agent loop on a task and a repo
  branch, a sort of "local worker", and returns a proposal branch. That's git-agent's
  `generate_with_plan` generalized beyond one file.

**C2: one Claude Code session with local sub-agents (needs a router change).**

- **Setup:** Claude Code points at the router.
  - The router passes `claude-*` model names through to Anthropic unchanged, with tools, streaming
    and cache markers.
  - It handles every other name locally.
  - The main session runs on Claude; agent files such as `.claude/agents/local-coder.md` with
    `model: brainiac` run on the cluster.
  - Claude hands bounded jobs to `local-coder` the way it would to any sub-agent.
- **Router work:**
  - a raw pass-through of `/v1/messages`, including the SSE stream, to `api.anthropic.com` for
    `claude-*` names;
  - behind the cloud gate: `cluster.cloud.enabled`, the daily budget, and the call log, priced from
    the stream's usage.
  - An `ANTHROPIC_API_KEY` on the router (or passed through from the client).
- **Claude Code:**
  - CLI ≥ 2.1.251, or leave `CLAUDE_CODE_SUBAGENT_MODEL` unset, so the agent file's `model:` wins;
  - `CLAUDE_CODE_MAX_CONTEXT_TOKENS` must not be set (the main model needs its real window), so the
    sub-agent's 32k limit has to be handled by keeping its tasks small;
  - the router's change 3 above serves as the backstop.
- **Strengths:**
  - Claude's judgement on the whole task;
  - local models doing the token-heavy middle;
  - one interface, one transcript;
  - the cloud gate's budget and log cover the Claude part.

## 3. Recommendation

1. **Done (2026-11-12): Mode A with `brainiac`.**
   - The `claude-local` launcher is in `cluster-build/ops/` and documented.
   - Router:
     - native default role is `brainiac`;
     - the prompt's real token count is reported;
     - Anthropic's "prompt is too long" HTTP 400 is returned.
   - See section 5.
2. **Done (2026-11-12): Mode B.** `claude-local --cluster`; see section 5. git-agent progress
   turned out not to be needed: a per-server `"timeout"` replaces Claude Code's idle limit.
3. **Then: test 64k.**
   - Per-model native `num_ctx`, then `gpt-oss:120b` at 64k.
   - Measure memory, and whether chat and the agent can share one window.
   - Upgrade the Ultra's Ollama.
4. **Later: Mode C2, Claude pass-through with local sub-agents.** It's the most capable setup, and
   it depends on the cloud gate being turned on with a key.

## 4. Risks and open questions

- **Contention:** an agent session and brainiac chat on the same model take turns and evict each
  other's cached prefix. With heavy use, give the agent its own model on defiant (`qwen3-coder` at
  64k fits beside `gpt-oss`).
- **Permissions:** a local model is more likely than Claude to run a bad shell command. Keep
  Claude Code's permission prompts on, and don't use `--dangerously-skip-permissions` with local
  models.
- **Not tested yet:** larger multi-file tasks, a Java/Gradle project, sessions long enough to
  compact, and Mode C2's sub-agent hand-off. These are the next measurements.

## 5. Phase 1 findings (2026-11-12)

These were measured with a stand-in Anthropic server, which reported chosen usage and errors to
Claude Code 2.1.236, and against Ollama 0.40.16 on defiant.

**When Claude Code compacts.**
- **Threshold:** window − max output − about 13,000 tokens.
  - **Default 32k output reservation:** compaction starts at about 1.5k, so every turn compacts.
  - **`CLAUDE_CODE_MAX_OUTPUT_TOKENS=8192`:** about 11.5k.
  - **Also telling it the window is 45,768 (32k + 13k):** about 24.5k.
- **`CLAUDE_AUTOCOMPACT_PCT_OVERRIDE`:** only lowers the threshold.
- **Launcher settings:** output 8192, window real + 10k, so compaction starts at about 21.5k of
  the real 32k. The stand-in confirmed it starts between 21k and 22k.
- **Thrashing:** if the prompt refills to the limit within 3 turns of a compaction, three times in
  a row, Claude Code stops with "Autocompact is thrashing". That points to a tool result too big
  for the window.

**What it reads.**
- **`message_delta.usage.input_tokens`:** this is the number compared against the window.
- **The router before phase 1:** sent 0, so Claude Code never compacted a local session. It now
  sends Ollama's `prompt_eval_count`.

**Prompt-too-long errors.**
- **HTTP 400 before the stream:** an `invalid_request_error` saying "prompt is too long: N tokens >
  M maximum" is recognized. Claude Code parses N and M, and compacts if the conversation has more
  than one exchange.
- **The same error inside an open stream:** an `event: error` is only retried as is.
- **How the router sends the 400:** a streamed request now waits up to 1 s for an immediate failure
  before opening the stream (`wire.anthropic.early-error-ms`).

**Ollama doesn't always refuse.**
- **llama.cpp engine (`qwen3-coder`):** answers HTTP 400 at once with "request (54508 tokens)
  exceeds the available context size (32768 tokens)". The router turns that into the 400 above.
- **Ollama's own engine (`gpt-oss`, `qwen3.5`):** doesn't refuse. A 24k prompt on a 16k
  `qwen3.5` was answered.
- **What the router does then:** it logs a warning and reports the real count, and Claude Code
  compacts on the next turn.
- **What prevents overflow for brainiac:** the usage report is the real safeguard. The 400 only
  helps the llama.cpp models.

**Live check.** The launcher against the deployed router (before this change) on brainiac:
- The `textstats` task passed, checked independently.
- It took 129 s, against 48 s in the earlier tuned run.
- This time the model also added possessive handling it wasn't asked for.

**Live after deploy (2026-11-12).**
- **Usage:** a native tool call on brainiac reported `"input_tokens":135` in `message_delta`.
- **Prompt too long:** a 54k-token prompt to `qwen3-coder` got HTTP 400 `invalid_request_error`,
  "prompt is too long: 54765 tokens > 32768 maximum", in 0.1 s.
- **A session that compacts:** `claude-local` on brainiac read six stdlib modules (70 KB), wrote
  NOTES.md and a test that checks it, then ran the test. It took 182 s, and the test passes when
  rerun independently. Per the router log:

  | Turns | Prompt size | What happened |
  |---|---|---|
  | 1–8 | 3.9k → 17.5k | the eight read and look-up calls |
  | 9 | 24.6k | the call that wrote NOTES.md (1.4k output) |
  | 10 | 25.9k | Claude Code's summary request (2.0k output) |
  | 11 onward | 11.9k → 14.0k | resumed with 5 messages, then edit, test run and finish |

  Every call fit the real 32k window.

**Java/Gradle task (2026-11-12).** `claude-local` on brainiac (`gpt-oss:120b`), one `-p` run, on
a small Java 21 Gradle project (`Money`, `Transaction`, `Ledger`, 3 JUnit tests, one failing). The
task had five parts:
1. Fix the failing test's root cause: `balance` summed in `double`, and `Money` rejects inexact
   amounts. Also fix "any other latent bug" (the hidden one: accounts compared with `==`).
2. Write a CSV importer with quoting, embedded line breaks, `""` escapes, validation, and errors
   that carry the record's first physical line.
3. Add `Ledger.monthlySummary` returning a `SortedMap<YearMonth, Money>`.
4. Add a `ledger.Main` CLI through Gradle's `application` plugin.
5. Write tests, and run `./gradlew --offline test` until it passes.

The model hadn't seen the 10 hidden tests used to judge the result.

| | Result |
|---|---|
| Time | 746 s, 36 model calls, `rc=0`, "All tests now pass" |
| Root cause | fixed properly (exact `Money` arithmetic, not a looser rounding mode); `==` → `equals` found unprompted |
| Its own tests | 6 (3 new), all pass on an independent rerun; it never edited `LedgerTest` |
| Hidden tests | 10 of 10 pass: quoting, multi-line memos, line numbers across quoted breaks and blank lines, unterminated quote, monthly summary, imported accounts matching literals |
| `ledger.Main` | **missing**: written to `…/48b2e8fc-…/java1/src/main/java/ledger/Main.java`, one hex digit off in the session directory. Moved into place it compiles and prints `2026-01 EUR 0.30` / `2026-02 EUR 12.50`, and `line 3: Invalid amount: 1.005` with exit 1 |
| Gradle | `application` plugin and `mainClass` added correctly |

What went wrong, from its tool log:
- **Garbled absolute paths.** The model retyped the 60-character session path in every call and
  got it wrong 4 times out of 30 (`cla-501`, `48b2e5fc…a2a3`, `claude-509`, `48b2e8fc`). Reads
  failed and were retried. The bad Write succeeded, because Write creates directories. Read,
  Write and Edit take absolute paths, so a short working path (`~/work/x`) would cut the risk.
- **No end check.** It claimed `Main` was created and never ran `./gradlew run`. Tests passing
  were its only check, and it wrote no test for `Main`.
- **Sloppy edits.** 6 Edit calls failed (old text not found, or identical old and new); one compile
  break (a loop pasted outside its method) was fixed on the next turn.

Its prompt grew from 4.2k to 21.1k tokens, so this run never compacted.

**Calls slow down as the prompt grows.** Late calls took 21–35 s for under 300 output tokens
(prompt 15.8k–21.1k). That is about 1.3 ms per prompt token, which looks like the whole prompt
re-read each call, not the cached-prefix behavior measured with `qwen3-coder` above. The model
ran 734 of the 746 s. This did not recur once the stray `web_search` calls (next paragraph)
stopped: in the rerun, calls at a 12–14k-token prompt took 1–4 s, against about 15 s at the same
size here. So the side traffic most likely broke the reuse, though how isn't confirmed: the
progress summaries still go to the fast model on the same Ollama.

**The router ran `web_search` on Claude Code's background requests (bug).** Claude Code `-p`
sends a periodic progress summary to the small model (`fast`), with no tools. Its text begins
"Current state: working…". The router didn't send it to native tool calling (no tools). Instead,
normal routing matched the whole-word recency keyword "current" to `web_search` (`SemanticRouter …
keyword=web_search (unsure, keyword kept)`). It ran 10 searches during the session, with the task
prompt as the query, through SearXNG to public engines. The narrated results came back in place of
the JSON Claude Code asked for. Claude Code retried ("Previous response was not valid JSON"), and
the router recorded them to session memory. **Fixed in frontend-protocols 3.3.1 (deployed
2026-11-12):** an Anthropic request that is unstreamed, has a `system` prompt and offers no tools is
flagged `AUXILIARY`. The router then runs it on the `:scorer` twin session, with no keyword tools
and no memory. Claude Code's own turns always stream, and the captured progress-summary request
had exactly that shape (`model: fast`, `max_tokens` 3072, no `stream`, no tools, no
`output_config`).

**Rerun after deploying 3.3.1 (`java2`, same task).** The router logged no `web_search`
dispatch. All 6 progress summaries went to `fast` on the `claude:…:scorer` session. The run took
227 s with 41 calls, against 746 s before, and its prompt peaked at 14.3k. It did less of the task:
- **Hidden tests:** 8 of 10 pass. Line numbers are wrong after a multi-line quoted field (4 instead
  of 6), and an unterminated quote reports line −1.
- **Gradle:** no `application` plugin, so `./gradlew run` doesn't exist. `Main.java` is in the
  right place this time.
- **Its own tests:** a separate `CsvImporterTest`; all its tests pass.

One run per setup is not enough to compare quality: the same model and prompt gave 10/10 with
a working build file once, and 8/10 with a missing build-file step the next time.

**Mode B (2026-11-12).** `claude-local --cluster`, Spock repo, brainiac:

| Run | Tool call | Result |
|---|---|---|
| Read a file | `git_ls_tree spock:master`, `git_cat_file spock:master:build.gradle` | right refs from the system-prompt hint; correct answer, 24 s |
| One-file review | `review_file` on `ConfigController.java` | git-agent 104 s; session 129 s; sound summary |
| Package review | `deep_code_review` on `…/conversations` (7 files) | git-agent 20.5 min, far past the 5-minute idle limit; Claude Code waited (per-server timeout); 38.5k-character report |

- **Cost:** the first prompt is 9.6k tokens (Mode A: 4.2k). After the 7-file report it was 17.9k.
- **Large results:** with `MAX_MCP_OUTPUT_TOKENS` set, Claude Code saves a larger result to a file
  and tells the model to read it; brainiac then used `Read` and answered correctly (stand-in, 40 KB).
  `Read` took the whole file at once, so the cap is a guard against overflow (a 25-file review,
  ~33k tokens, which brainiac's engine would not refuse), not a saving. The launcher sets 8000.
- **Reading reports:** brainiac's "findings" from the package review described the coder's proposed
  diff (removing `synchronized`, an invalid compact constructor) as if it were the current code.
  Retested on `ConversationStore.java` with a hint that the diff is a proposal (326 s): asked for
  "problems in the current code", it still listed two that exist only in the proposal (an
  `isConversationFile` method reference, an unused `Objects` import). The cause is the report
  itself: `review_file` / `deep_code_review` return a rewrite plus two critics' reviews *of the
  rewrite*, so nothing in them describes the current file. The launcher's hint now says the
  critics' findings are about the proposed code. Retested with that wording (274 s): still wrong.
  All three "key problems in `ConversationStore.java`" (a `List.copyOf` NPE risk, an extra sort in
  `list()`, an unmodifiable list) exist only in the rewrite; brainiac called them "the new
  overload" and "now sorts", but presented them as the file's problems. A system-prompt note
  doesn't override the report's own headings ("Unified Diff (Coder improvements)", "Critic 1 —
  Correctness & Bugs"); the fix belongs in git-agent's report.

**Mode B: generating an app with `create_app` (2026-11-12).** `claude-local --cluster` (with
`create_app` allowed via `CLAUDE_LOCAL_CLUSTER_SKIP`) was asked for a company-admin backend and
React frontend: employees, departments, roles with salary bands, salary history, validation, H2
seed data, CORS, tests. brainiac made one well-formed `create_app` call (`react+backend`, a
faithful description; it added "use MUI" itself) and reported the paths. The call took 51 min
(3,059 s): 54 files for `company-admin-api`, 30 for `company-admin-web`. Checked in scratch
copies (the originals in `~/ai-env/git-agent-workspace/new/` are untouched):

| | Backend (Spring Boot 3.2.5, Java 21) | Frontend (Vite + React + MUI) |
|---|---|---|
| Builds as generated | No | No |
| Fixes to compile | 7: no `gradlew`/wrapper jar (binary, skipped); `bootJar {}` Kotlin DSL error; 3 files holding two copies of the class (one ending in a leaked `=== END ===` marker); missing `ResourceNotFoundException`; broken, unused `SalaryBandValidator` (missing annotation, nonexistent API); controllers calling service methods by other names (`SalaryRecordController` matched none) | 2 syntax fixes and a missing `tsconfig.node.json`, then **182 type errors** in 21 of 30 files (64 unused names); imports of packages not in `package.json` (`react-query`, `dayjs`), MUI Timeline (it's in `@mui/lab`), wrong icon names, named imports of default exports, 4 local modules never generated. Not fixed: it would be a rewrite |
| Tests | 24 generated, 19 pass; the 5 failures are test bugs (a plain `ObjectMapper` without JSR-310; a mock expecting one lookup where the code makes two) | none |
| Runs | After removing an invalid JPQL query that stopped startup | — |
| Works | Unique email, salary band (400), salary history on create and raise, department payroll, 404s, 409 on deleting a role in use, CORS for :5173 | — |
| Broken | `GET /departments/{id}/employees` 500 (lazy loading); employee JSON has no department or role; creating a role with whole-number JSON 500 (cast); an unknown path 500 instead of 404; employees at `/api/employee`, others plural | Calls `/employees` and `/salary-records`; the backend serves `/employee` and `/salaryrecords` |

Also: the backend repo holds a second, stray React app in `frontend/` (22 files), and both default
to port 8080, which on defiant is the router.

The pattern behind most failures: `create_app` writes each file in a separate coder call that
sees the plan and earlier files but checks nothing, so names drift between files (controller vs
service, frontend vs backend paths, imports vs exports), and nothing is compiled. Mode B itself
worked: the 51-minute call completed under the one-hour per-server timeout.

**Fixes (2026-11-13, git-agent; not yet deployed).** create_app now:
- takes optional `baseName` (else the planner names it, made free with `-2`, …) and `port`
  (default `git-agent.create-app.default-port`, 8180);
- for a backend with a frontend, has the planner write one OpenAPI contract (`openapi.yaml`,
  YAML-checked, one retry) that both repos get and every prompt carries;
- gives each coder prompt the declarations of every other file plus the full text of related ones;
- cuts each answer to one file (leading `=== FILE:` line, later markers, a second Java `package`);
- adds its own Gradle 9.9.1 wrapper, the contract and build folders in `.gitignore`;
- builds each app (`./gradlew build`; `npm install --ignore-scripts` + `tsc` + `vite build`), and
  on failure lets the planner name files to fix, create or delete and the coder rewrite them, up to
  3 rounds; a build still failing is committed `[does-not-compile]`.

New tool `enhance_app` (`name`, `description`) changes a create_app repo or set: contract update
if needed, change plan (write / `DELETE` per file), rewrite, build and repair, one commit on the
current branch with an undo command. The Mode B limits went to 3 hours: the launcher's per-server
timeout, the router's `mcp.http.servers[0].timeout-seconds` and `spring.mvc.async.request-timeout`.
`claude-local --cluster` now includes `create_app` and `enhance_app`.

**End-to-end reruns (2026-11-13, a local test git-agent on port 18082, same request, no
`baseName`).** Neither run produced an app that builds yet; each found a cause, now fixed:

| Run | Time | Backend | Frontend | Cause → fix |
|---|---|---|---|---|
| 1 (`hr-payroll-tracker`) | 101 min | Gradle: "does not contain a Gradle build" (all 3 repair rounds) | 1 type error (callback signature) | The plan put every backend file under `hr-payroll-tracker-api/`, next to a `frontend/` folder → planned paths are mapped to the repo (`AppGenerator.inRepo`: leading repo name dropped, other parts' folders left out) and every planner prompt says the repo holds only its part |
| 2 (`company-manager`) | 106 min | `build.gradle.kts`: `filtering { }` unresolved (3 rounds didn't fix it); behind it, 101 javac errors from the package split `commanitymanager` / `companymanager` | `api.types.ts`: unterminated template literal (after a 12-file repair round) | git-agent writes `build.gradle.kts` / `settings.gradle.kts` itself, and the Java package is fixed (`com.example.<name>`) and in every prompt |
| 3 (`company-manager`) | 103 min | One package throughout; **main code compiles**. Two test files ended in the model's own markup (`</parameter>`, `</antThinking>`), so javac stopped there and the repair rounds never saw the 22 real test errors behind them | `npm install` ERESOLVE: the coder added `stylelint` 16 with a config needing 15. Past that (`--legacy-peer-deps`): two `.tsx` files with markup debris (`</output>`, a lone `>`), then only `Cannot find type definition file for 'node'` | `singleFile` drops bare tag lines (and lone `<`/`>`) at either end of a file, except in HTML/XML/SVG/Vue/Markdown; npm installs with `--legacy-peer-deps`; the React notes say devDependencies hold no linters and `tsconfig.json` has no `types` list |
| 4 (`company-manager`, live git-agent through the router) | 122 min | Main code 4 javac errors: `GlobalExceptionHandler` imports `service.ConflictException` / `ValidationException`, which no file defines; three repair rounds never created them (round 3 rewrote 31 files) | 78 TS errors, mostly two files with no imports at all (`hooks.ts`, `RoleList.tsx`): the coder split each file into an imports block and a body block, and `LlmText.code` kept only the larger | Repair rounds add "create class X" for every javac `symbol: class X / location: package <app package>` and keep at most 10 files (new and build-output-named first); create_app joins same-language code blocks of one answer (`LlmText.codeJoined`) |
| 5 (`hr-manager-app`, through the router) | 103 min | **One javac error**: `SalaryBandViolationException` ends in `import java.math.BigDecimal;` after the class — the coder sent the class, then the missing import in a block of its own, and `codeJoined` joined them in order | **One file**: `EmployeeDetailPage.tsx` has `className={styles.infoValue salary}` (invalid JSX); only one repair round ran, because the planner's answer named no file it could parse and the loop stopped | `codeJoined` puts import-only blocks first (after a `package` line); every project file the build output names gets a repair line (`AppGenerator.namedFileLines`), so a round never stops empty while the build names a file |
| 6 (`company-manager-2`, through the router) | 101 min | **Main code compiles**; 7 javac errors, all in two tests: `DepartmentServiceTest` calls `findAll()` / `findById()` / `findEmployeesByDepartment()` on a service with `listAll()` / `getById()` / `listEmployees()`, and a repository method `findByDepartment_Id` that is `findByDepartmentId`. Three rounds rewrote 10 main files, not the tests | **Main code compiles**; 9 TS errors, all in two tests calling `new ApiException(404, 'Not Found', …)` on a constructor `(message, status, errors)` | When every error line names a test, the planner is skipped and each failing test is repaired against the full text of the app files it names, told to change the test, not the code (`AppGenerator.errorFiles`, `codeUnderTest`) |
| 7 (`company-manager-3`, through the router) | 109 min | Round 1 tests-only fixed one test; round 2 (planner, 9 files) and round 3 (tests-only, 3 files) left **1 error**: a test imports `MockitoExtension` from `org.springframework.test.context.junit.jupiter` | Round 1 tests-only, then rounds 2 (6 files) and 3 (10 files) by the planner; round 3 rewrote `package.json` with a trailing comma and a package that doesn't exist, so the install failed and hid 7 type errors | Wrong imports corrected from the classpath (`ImportFixer`); a round that makes the build worse is undone (`BuildScore`); coder JSON must parse (`checkedJson`); the report lists every round's score and first errors |
| 8 (`hr-manager`, through the router) | 72 min | Round 1 created two missing exception classes: **everything compiles, 59 of 84 tests pass**. Rounds 2 and 3 (planner, 10 files each, seeing only "25 failed") broke compilation and were undone | One error: `tsconfig.json` references a `tsconfig.node.json` nobody wrote. No repair line named `tsconfig.json` (a top-level file), so the planner rewrote a page, which the coder sent twice (80 duplicate identifiers); both rounds undone | Top-level files named as compiler locations; missing tsconfig references dropped without a model; a repeated TS/JS file cut; failed tests read from the JUnit reports into the repair prompt and the score |
| 9 (`company-manager`, through the router) | 79 min | Round 1 got the main code compiling; round 2 left one syntax error, a stray `</thinking>` line ending a test (kept because a blank line followed it); round 3 fixed it, revealing 10 real test errors, and was undone as "worse" | **Code compiles**; three test-only rounds took `App.test.tsx` from 25 errors to 1, all "`@testing-library/react` has no exported member `screen`": its peer `@testing-library/dom` was never installed. With it added, the app builds (checked on a copy) | Stray tags stripped past blank lines; `@testing-library/dom` added when missing (and named in the React notes); clearing syntax errors no longer counts as worse |

Both times the contract was identical in both repos and the files sat at the repo root
(run 2), so the contract and path fixes held. One coder call hit the 10-minute Ollama timeout once
and succeeded on the retry. The frontends each ended one or two errors short; a repair round that
rewrites many files can introduce new errors, which is worth watching on the next run.

**Still open.**
- git-agent's review reports describe a proposed rewrite, not the current file, and the launcher's
  note doesn't stop brainiac reporting them as the file's problems (two runs): retitle the report's
  sections ("Proposed rewrite", "Critics' review of the proposed rewrite") and add a section on
  the current code (or have the critics review the original too);
- `create_app` output didn't build: run 9 (2026-11-15, 79 min) left the web app one missing package
  (`@testing-library/dom`) from building and the API's main code compiling with only test errors;
  the run 9 fixes are built (2026-11-15). Then rerun the company-admin request through `claude-local --cluster`;
- confirm the prompt-reuse slowdown is gone on a longer run (past 20k);
- the brainiac results vary run to run: repeat runs before comparing setups;
- larger multi-file tasks;
- Mode C.
