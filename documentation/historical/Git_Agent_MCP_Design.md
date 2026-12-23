# Git Agent MCP Service — Design

> **Archived 2026-11-10 — implemented.** git-agent is built and deployed; its current behavior is documented in `~/git/ai/git-agent/CLAUDE.md`. The router connects to it as `mcp.http.servers[0]` (`mcp.properties`).

**Status:** Implementation complete — all six tools built and verified; pending M2 Ultra deployment  
**Depends on:** Mac Studio M2 Ultra (primary inference node), Mac Studio M2 Max (critics at 10.0.1.247), local git server with SSH access  
**Related:** `Retired_Hardware_Reuse_Design.docx` (Mac Pro code-execution sandbox role)

---

## 1. Overview

`git-agent` is a standalone Spring Boot service that exposes git-aware code operations as MCP
tools. The router imports it via the existing `mcpclient` mechanism and advertises its tools to
Claude Code alongside the cluster's own tools. From the client's perspective, calling
`review_file`, `add_unit_tests`, or `fix_issue` is identical to calling any other MCP tool —
the git operations, Ollama inference, and diff generation are fully encapsulated inside the
service.

### Problem it solves

The router's current `review_file` pipeline reads file content and passes it as raw text to
the Coder and Critics. This forces chunking (4 000 chars per chunk, driven by the 8 k context
window of the 7b models), produces bullet-point suggestions rather than an actionable revised
file, and means Critics review the original code rather than a proposed change.

Passing a git reference (`repo:branch:filepath`) instead of raw content fixes all three
problems:

| Current pipeline | git-agent pipeline |
|---|---|
| Router reads file, chunks at 4 000 chars | Service fetches full file via git, no chunking |
| Coder returns bullet-point suggestions | Coder returns a complete revised file |
| Critics review the original code | Critics review a compact `git diff` |
| No traceability | Every operation tied to a repo/branch/commit |
| No write-back | Optional commit of Coder output back to branch |

---

## 2. Infrastructure

### 2.1 Host: Mac Studio M2 Ultra (`<ULTRA_IP>`)

The service runs on the M2 Ultra for two reasons:

1. **Ollama co-location for the heavy calls** — Coder and Planner calls go to `localhost:11434`
   on the Ultra. These are the most context-intensive steps; keeping them local avoids a network
   hop and model-swap contention from a remote caller.
2. **Node utilisation** — when no git-agent tool call is in flight, the Ultra continues serving
   Strong/Planner/Coder traffic. The node is never idle.

The M2 Ultra runs:
- `qwen2.5-coder:32b` — Coder role (swaps in on demand alongside the 235b model)
- `qwen3:235b-a22b` — Planner / StrongAgent role (upgrade from `qwen3:30b-a3b` on M2 Max)

Critic calls go **over the network** to the M2 Max (10.0.1.247), which runs `qwen2.5:32b` for
the cluster's critic role. This is the only remote hop in the pipeline; Critics are parallel,
fast relative to Coder, and the 32b upgrade (from the previous 7b) more than offsets the
negligible LAN latency.

### 2.2 Git server access

- Local self-hosted git server (Gitea/Forgejo or bare SSH repos) on the LAN
- SSH key pair generated on the Mac Studio; public key authorised on the git server
- Service shells out to the system `git` binary via `ProcessBuilder` — no JGit dependency
- Repos are addressed by short name (e.g. `Ai-router`) mapped to full SSH URLs in
  `application.properties`
- Git server: Synology NAS at `synology:29418` (non-standard SSH port)
- No git server runs on the Mac Studio — the service SSHes from the Studio to the Synology

#### SSH key setup (one-time, on Mac Studio)

```bash
# 1. Generate a dedicated key pair for the git-agent service
ssh-keygen -t ed25519 -f ~/.ssh/id_git_agent -C "git-agent@ultra.blantz.net" -N ""

# 2. Add the Host alias to ~/.ssh/config so git resolves 'gitserver' correctly
cat >> ~/.ssh/config << 'EOF'
Host gitserver
    HostName synology
    Port 29418
    User git
    IdentityFile ~/.ssh/id_git_agent
    StrictHostKeyChecking accept-new
EOF

# 3. Authorise the public key on the git server
#    (copy the output of the next command and add it to the git server's authorised keys)
cat ~/.ssh/id_git_agent.pub

# 4. Smoke-test the connection (port 29418 via the alias)
ssh -T gitserver

# 5. Create the workspace directories
sudo mkdir -p /opt/git-agent/repos /opt/git-agent/work
sudo chown -R brian:staff /opt/git-agent
```

### 2.3 Local workspace layout

```
/opt/git-agent/
├── repos/
│   ├── Ai-router.git/        ← bare clone cache; updated by git fetch on each request
│   └── ingest-watcher.git/
└── work/
    └── {repo}/{proposal-branch}/   ← ephemeral local working directory; deleted after push
```

Local working directories are ephemeral — created per tool call, used to perform edits,
then **deleted from the server immediately after the proposal branch is pushed**. If the JVM
exits mid-operation a startup cleanup pass removes any stale work directories.

The proposal branch itself (on the git server) is **not** deleted. See Section 2.4.

---

### 2.4 Proposal-branch model

All write-back tools (`add_unit_tests`, `fix_issue`, `document_file`) follow a
**propose-don't-commit-to-source** model:

1. A new branch is created from the source branch named
   `git-agent/{tool}/{source-branch}/{yyyyMMdd-HHmmss}` (e.g.
   `git-agent/fix-issue/main/20240612-143022`).
2. The Coder's output is committed to the proposal branch and pushed to the git server.
3. The local working directory under `/opt/git-agent/work/` is deleted.
4. The source branch is never touched.

The proposal branch remains on the server until the user decides:

| Action | Command |
|---|---|
| Accept — merge into source branch | `git merge git-agent/fix-issue/main/20240612-143022` |
| Reject — delete the proposal branch | `git push origin --delete git-agent/fix-issue/main/20240612-143022` |
| Abandon — do nothing; branch is pruned | Periodic `git remote prune` or manual cleanup |

The tool return value always includes the proposal branch name so the user can act on it
immediately.

`review_file` does not write back to any branch and is unaffected by this model.

---

## 3. Router Integration

### 3.1 Import mechanism

The router already supports two MCP import modes via `mcpclient`:

- **Subprocess JAR** — JAR dropped in `src/main/resources/mcp/`; launched as a subprocess at
  startup; communicates over stdio.
- **HTTP endpoint** — external service at a configured URL; communicates over HTTP MCP
  JSON-RPC.

`git-agent` uses the **HTTP endpoint** mode. It is a long-running Spring Boot service, not a
subprocess, because it maintains the local bare clone cache and working trees between calls.

```properties
# Ai-Router application.properties — HTTP MCP server via the mcpclient mcp.http.servers[*] block.
# (The base URL is the host; the client appends /mcp itself.)
mcp.http.servers[0].name=git-agent
mcp.http.servers[0].url=http://10.0.1.247:8082
mcp.http.servers[0].timeout-seconds=600
# mcp.http.servers[0].headers[0]=X-API-Key: <secret>   # if the service requires auth
```

The router's `ExternalMcpRegistry` (in the `net.blantz:mcpclient` library) connects each enabled
`mcp.http.servers[*]` entry at startup, discovers the tools via `listTools()`, and surfaces them
to `ClusterMcpTools` through the `LocalConfig` seam (`ClusterConfig.allToolDefinitions()`); they
are then advertised to Claude Code in every `/v1/messages` response. No router code changes are
required beyond the properties entry.

### 3.2 Tool name prefix

MCP tools imported via `ExternalMcpRegistry` are advertised to Claude Code with a
`mcp__private-cluster__` prefix (the router's MCP server name). Git-agent tools follow the
same convention:

```
mcp__private-cluster__review_file
mcp__private-cluster__add_unit_tests
mcp__private-cluster__fix_issue
mcp__private-cluster__document_file
mcp__private-cluster__deep_code_review
mcp__private-cluster__generate_with_plan
```

---

## 4. MCP Tool Definitions

All tools accept a git reference in the form `repo:branch:filepath`. The `filepath` is
relative to the repository root.

**Example:** `Ai-router:main:src/main/java/net/blantz/airouter/service/ClusterService.java`

---

### 4.1 `review_file`

**Purpose:** Full Coder + dual-Critic review of a single file. Coder produces a revised
version; Critics review the diff between original and revised.

**Input parameters:**

| Parameter | Type | Description |
|---|---|---|
| `ref` | string | `repo:branch:filepath` |

**Output:** Markdown report containing the unified diff, Coder rationale, Critic 1 findings,
and Critic 2 findings.

**Pipeline:**

```
1. git fetch origin                         → update bare clone cache
2. git worktree add {workDir} {branch}      → check out branch into ephemeral working tree
3. Read {workDir}/{filepath}                → original file content
4. Coder (qwen2.5-coder:32b, numCtx=32768)
   Prompt: "Return the complete revised file with all improvements applied.
            Output only the file content — no explanation, no markdown fences."
   → revised file content
5. Write revised content to {workDir}/{filepath}
6. git diff --unified=5 {filepath}          → compact unified diff (within working tree)
7. Critic 1 (qwen2.5:32b, numCtx=8192, → M2 Max) ─┐
   Prompt: filepath + original + diff               │ parallel
   "Review this diff for correctness bugs,          │
    logic errors, edge cases, null risks"           │
                                                    │
   Critic 2 (qwen2.5:32b, numCtx=8192, → M2 Max) ─┘
   Prompt: filepath + original + diff
   "Review this diff for design quality,
    SOLID/DRY violations, security, performance"
8. git worktree remove --force {workDir}    → delete ephemeral working tree
9. Return: diff block + Critic 1 + Critic 2
```

**Context window note:** The diff passed to Critics is typically 1–3 k chars — well within
the current 8 k context window. The full file passed to Coder is typically 5–20 k chars;
this requires `numCtx=32768` on the 32b model, which fits comfortably in the Mac Studio's
32 GB unified memory.

---

### 4.2 `add_unit_tests`

**Purpose:** Generate complete JUnit 5 test classes for a source file, a directory, or an
entire repo branch, and commit them all to a single proposal branch. Skips any source file
that already has a corresponding test class.

**Input parameters:**

| Parameter | Type | Description |
|---|---|---|
| `ref` | string | `repo:branch:filepath` (single file or directory) or `repo:branch` (whole repo — walks `src/main/java/`) |

**Path resolution:**

| `ref` form | Behaviour |
|---|---|
| `repo:branch:path` (`.java` file) | Generate test for that file only |
| `repo:branch:path` (directory) | Walk recursively; generate tests for every `.java` file found |
| `repo:branch` (no path) | Walk entire `src/main/java/`; generate tests for all source files |

**Output:** Proposal branch name, commit SHA, and list of generated test file paths. Files skipped (existing tests) are noted separately.

```
Proposal branch: git-agent/add-unit-tests/{branch}/{timestamp}

Accept:  git merge git-agent/add-unit-tests/{branch}/{timestamp}
Discard: git push origin --delete git-agent/add-unit-tests/{branch}/{timestamp}
```

**Pipeline:**

```
1. git fetch origin                         → update bare clone cache
2. git checkout -b git-agent/add-unit-tests/{branch}/{timestamp} {branch}
                                            → create proposal branch from source
3. Checkout proposal branch into local working directory
4. FileWalker.resolveJavaFiles(workDir, path)
   → list of .java source files (skips src/test/; skips files whose FooTest.java
     already exists in src/test/)
5. For each source file:
   a. Read {workDir}/{filepath}             → source file content
   b. Coder (qwen2.5-coder:32b)
      Prompt: "Generate a complete, compilable unit test class for this file.
               Use JUnit 5 and Mockito. Output only the Java source — no explanation."
      → test class source
   c. Derive test file path from source path
      (e.g. src/main/java/net/blantz/Foo.java → src/test/java/net/blantz/FooTest.java)
   d. Write test file to working directory
   e. git add {test file path}
6. git commit -m "Add unit tests [{n} files] [git-agent]"
7. git push origin git-agent/add-unit-tests/{branch}/{timestamp}
8. Delete local working directory           ← source branch untouched
9. Return: proposal branch name + commit SHA + list of generated test paths + list of skipped paths
```

**Note:** For large repos the commit bundles all generated test files together. If only a
subset of files need tests, prefer a directory-scoped ref rather than the whole-repo form to
keep the proposal branch focused.

---

### 4.3 `fix_issue`

**Purpose:** Apply a described fix to a file and commit the result.

**Input parameters:**

| Parameter | Type | Description |
|---|---|---|
| `ref` | string | `repo:branch:filepath` |
| `description` | string | Plain-English description of the issue to fix |

**Output:** Proposal branch name, commit SHA, and unified diff of the change.

```
Proposal branch: git-agent/fix-issue/{branch}/{timestamp}

Accept:  git merge git-agent/fix-issue/{branch}/{timestamp}
Discard: git push origin --delete git-agent/fix-issue/{branch}/{timestamp}
```

**Pipeline:**

```
1. git fetch origin                         → update bare clone cache
2. git checkout -b git-agent/fix-issue/{branch}/{timestamp} {branch}
                                            → create proposal branch from source
3. Checkout proposal branch into local working directory
4. git show {branch}:filepath               → original content
5. Coder (qwen2.5-coder:32b)
   Prompt: "Fix the following issue in this file: {description}
            Return the complete revised file — no explanation, no fences."
   → revised content
6. Write revised file to working directory
7. git diff original revised               → diff for return value
8. git add {filepath}
9. git commit -m "Fix: {description} [git-agent]"
10. git push origin git-agent/fix-issue/{branch}/{timestamp}
11. Delete local working directory          ← source branch untouched
12. Return: proposal branch name + commit SHA + diff
```

---

### 4.4 `document_file`

**Purpose:** Generate or update Javadoc / docstrings for a source file or every source file
under a directory (recursive). Each file is processed individually and committed together in
one proposal branch.

**Input parameters:**

| Parameter | Type | Description |
|---|---|---|
| `ref` | string | `repo:branch:filepath` — filepath may be a `.java` file or a directory |

**Path resolution:**

| `ref` path | Behaviour |
|---|---|
| `.java` file | Document that single file |
| directory | Walk the tree recursively; document every `.java` file found |

**Output:** Proposal branch name, commit SHA, and unified diff of all documentation additions.

```
Proposal branch: git-agent/document-file/{branch}/{timestamp}

Accept:  git merge git-agent/document-file/{branch}/{timestamp}
Discard: git push origin --delete git-agent/document-file/{branch}/{timestamp}
```

**Pipeline:**

```
1. git fetch origin                         → update bare clone cache
2. git checkout -b git-agent/document-file/{branch}/{timestamp} {branch}
                                            → create proposal branch from source
3. Checkout proposal branch into local working directory
4. Resolve file list from path
   (single file → [filepath]; directory → recursive walk for *.java)
5. For each file:
   a. git show {branch}:{filepath}          → original content
   b. Coder (qwen2.5-coder:32b)
      Prompt: "Add or update Javadoc for all public classes, methods, and fields in this file.
               Preserve all existing code exactly. Return the complete file."
      → documented content
   c. Write file to working directory
   d. git diff original documented          → per-file diff
   e. git add {filepath}
6. git commit -m "Add Javadoc to {path} [git-agent]"
7. git push origin git-agent/document-file/{branch}/{timestamp}
8. Delete local working directory           ← source branch untouched
9. Return: proposal branch name + commit SHA + aggregated diff
```

---

### 4.5 `deep_code_review`

**Purpose:** Coder + dual-Critic review of a file, directory, or entire repository branch.
Replaces the router's paste-based `deep_code_review`, which fails on large inputs by forcing
all content into a single context window. The git-ref approach fetches only what is needed
and processes files individually.

**Input parameters:**

| Parameter | Type | Description |
|---|---|---|
| `ref` | string | `repo:branch` (whole repo) or `repo:branch:path` (path = file or directory) |

**Output:** Markdown review report. No write-back — this tool does not create a proposal
branch. (Use `review_file` for single-file review with a diff; use this tool when you want
broad coverage of a directory or whole project.)

**Scope resolution:**

| `ref` form | Behaviour |
|---|---|
| `repo:branch` | Walk all source files under `src/main/java`; review each |
| `repo:branch:path` (directory) | Walk all `.java` files under `path`; review each |
| `repo:branch:path` (file) | Review that file only (same pipeline as `review_file`) |

**Pipeline (per file):**

```
1. git fetch origin                         → update bare clone cache
2. git worktree add {workDir} {branch}      → check out branch into ephemeral working tree
3. FileWalker.resolveJavaFiles(workDir, path) → list of .java source files (skips src/test/)
4. For each file:
   a. Read {workDir}/{filepath}             → original file content
   b. Coder (qwen2.5-coder:32b, numCtx=32768)
      "Return the complete revised file with all improvements applied."
      → revised file content
   c. Write revised content to {workDir}/{filepath}
   d. git diff --unified=5 {filepath}       → compact unified diff (within working tree)
   e. Restore original file content         ← read-only: no commit, no proposal branch
   f. Critic 1 (qwen2.5:32b, → M2 Max)    ─┐
      filepath + original + diff             │ parallel
      "Review for correctness bugs,          │
       logic errors, edge cases, null risks" │
                                             │
      Critic 2 (qwen2.5:32b, → M2 Max)    ─┘
      "Review for design quality,
       SOLID/DRY violations, security, perf"
5. git worktree remove --force {workDir}    → delete ephemeral working tree
```

Multi-file runs aggregate the per-file results into a single markdown report ordered by file
path. The working tree is checked out so Coder and Critics have proper file context; all
changes are discarded (original restored before worktree removal).

---

### 4.6 `generate_with_plan`

**Purpose:** Full multi-stage code generation that commits results to a proposal branch.
Adds a plan sanity check before coding begins and an acceptance feedback loop after review,
so the committed result is verified against the original requirement before the user sees it.

**Input parameters:**

| Parameter | Type | Description |
|---|---|---|
| `ref` | string | `repo:branch:filepath` — target file to create or replace |
| `description` | string | Plain-English description of what to implement |

**Output:** Proposal branch name, commit SHA, final plan, acceptance verdict, and classified
critic findings (blockers vs. suggestions). A warning is included if the result was committed
after exhausting retries without an ACCEPT verdict.

```
Proposal branch: git-agent/generate-with-plan/{branch}/{timestamp}

Accept:  git merge git-agent/generate-with-plan/{branch}/{timestamp}
Discard: git push origin --delete git-agent/generate-with-plan/{branch}/{timestamp}
```

**Pipeline overview:**

```
Description
    │
    ▼
[Stage 1] Planner (/think)
    │
    ▼ plan
[Stage 2] Plan Sanity Check
    ├── APPROVED  ──────────────────────────────────────────┐
    └── GAPS FOUND → Planner revision (once) ──────────────┤
                                                            ▼ final plan
                                          [Stage 3] Coder  ◄──────────────────────┐
                                                    │                              │
                                                    ▼ diff                         │
                                          Critics (parallel)                       │
                                                    │                              │ synthesised
                                                    ▼ findings                     │ feedback
                                          [Stage 4] Acceptance Agent               │ (max 2 retries)
                                                    ├── ACCEPT → commit            │
                                                    └── REWORK ────────────────────┘
                                                               (on retry exhaustion: commit best + warning)
```

**Detailed pipeline:**

```
// ── Stage 1: Plan ────────────────────────────────────────────────────────────

1. git fetch origin                            → update bare clone cache
2. git checkout -b git-agent/generate-with-plan/{branch}/{timestamp} {branch}
3. Checkout proposal branch into local working directory
4. git show {branch}:{filepath} if exists      → existing file content (context only)

5. Planner (qwen3:235b-a22b, /think)
   Prompt: "Break down this feature into a clear, numbered implementation plan: {description}
            If a current file is provided, your plan should account for its existing structure."
   → numbered plan

// ── Stage 2: Plan Sanity Check ───────────────────────────────────────────────

6. Plan Sanity Check (qwen3:235b-a22b, /think)
   Inputs: original description + plan
   Prompt: "Does this plan fully address the requirement below? List any gaps or missing
            steps concisely. If the plan is complete, respond with APPROVED and nothing else.

            Requirement: {description}
            Plan: {plan}"
   → "APPROVED" | list of gaps

   If gaps found (one revision only):
     6a. Planner (qwen3:235b-a22b, /think)
         Prompt: original description + original plan + gaps
         "Revise this plan to address the following gaps: {gaps}"
         → revised plan → final_plan
   Else:
     final_plan = plan from step 5

// ── Stage 3: Code + Review (loop, max 3 attempts total) ──────────────────────

7. Coder (qwen2.5-coder:32b, numCtx=32768)          [attempt n of 3]
   Prompt: "Implement the following plan: {final_plan}
            Target file: {filepath}. Output only the file content — no explanation.
            {if attempt > 1: 'A previous attempt was rejected. Address these specific
            issues: {acceptance_feedback}'}"
   → generated file content

8. Write generated content to {workDir}/{filepath}
   git diff --unified=5 {filepath}                   → diff

9. Critic 1 (qwen2.5:32b, → M2 Max)       ─┐
   Inputs: filepath + final_plan + diff       │ parallel
   "Review for correctness bugs,              │
    logic errors, edge cases, null risks"     │
                                              │
   Critic 2 (qwen2.5:32b, → M2 Max)       ─┘
   "Review for design quality,
    SOLID/DRY violations, security, perf"

// ── Stage 4: Acceptance ───────────────────────────────────────────────────────

10. Acceptance Agent (qwen3:235b-a22b, /think)
    Inputs: description + final_plan + diff + critic_1_output + critic_2_output
    Prompt:
      "You are reviewing an AI-generated code change against its original requirement and plan.

       Requirement: {description}
       Plan: {final_plan}
       Diff: {diff}
       Critic 1 findings: {critic_1}
       Critic 2 findings: {critic_2}

       Answer the following:
       1. Does the diff implement the plan? (yes/no, with reason if no)
       2. Classify each critic finding as BLOCKER (must fix before accepting) or
          SUGGESTION (valid but not blocking).
       3. Verdict: ACCEPT or REWORK.
       4. If REWORK: provide a concise, numbered list of required changes for the coder.
          Be specific — reference line numbers or method names where possible.
          Do not include suggestions in this list."
    → {
        implements_plan: bool,
        blockers: [...],
        suggestions: [...],
        verdict: "ACCEPT" | "REWORK",
        feedback: "..."        // populated only on REWORK
      }

    If ACCEPT → proceed to commit
    If REWORK and attempts_remaining > 0:
      → restore {workDir}/{filepath} to original content
      → decrement attempts_remaining, acceptance_feedback = response.feedback
      → go to step 7
    If REWORK and attempts_remaining == 0:
      → proceed to commit with warning

// ── Commit ───────────────────────────────────────────────────────────────────

11. git add {filepath}
12. git commit -m "Implement: {description} [git-agent]"
    (or "Implement: {description} [git-agent][max-retries]" if exhausted)
13. git push origin git-agent/generate-with-plan/{branch}/{timestamp}
14. Delete local working directory              ← source branch untouched

15. Return:
    - proposal branch name + commit SHA
    - final_plan
    - acceptance verdict + number of coder attempts used
    - blockers (critic findings classified as blocking)
    - suggestions (critic findings classified as non-blocking)
    - warning if max retries reached without ACCEPT verdict
```

**Implementation notes:**
- Plan Sanity Check and Acceptance Agent use direct `OllamaChatModel` calls within
  `GenerateWithPlanTool.java` — no new `@AiService` beans. Same pattern as `GenerateImageTool`.
- Both reasoning steps use `qwen3:235b-a22b` on the Ultra — same endpoint as the Planner,
  no additional model swaps.
- Critics re-run on every coder attempt since the diff changes each pass.
- The acceptance prompt assembles description + plan + diff + two critic outputs. Diff rather
  than full file content is used throughout to keep context compact. If the assembled prompt
  exceeds 32k tokens, diff is truncated to 8k chars with a note in the output.

---

## 5. Build / Verify Loop (Future Phase)

Once the service is stable, a build step can be added after the Coder produces a revised or
new file. The build step provides a ground-truth signal: the code either compiles and passes
tests or it does not. This closes the verify loop that pure LLM review cannot provide.

**Proposed loop for `fix_issue` and `add_unit_tests`:**

```
Coder output
     │
     ▼
  Build (./gradlew compileJava testClasses)
     │
  ┌──┴──────────────────────┐
  │ Success                 │ Failure (stdout/stderr)
  ▼                         ▼
Commit + push          Feed errors back to Coder
proposal branch              │
Delete local work dir  Retry (max 3 attempts)
                             │
                       Still failing → delete local work dir,
                                       return error report, no commit
```

On success the proposal branch is on the git server (never the source branch) and the local
working directory has been deleted. The user merges or discards per the model in Section 2.4.

The service shells out to the project's build tool in the working tree. stdout/stderr from
the build is captured and injected into the Coder's next prompt as context. No separate
sandbox infrastructure is needed — the working tree is already isolated per request.

**Why the Mac Pro (10.0.1.250) is also relevant here:**  
The Mac Pro runs the code-execution sandbox role in the cluster. For test execution (not just
compilation), sandboxed Docker containers on the Mac Pro (no network, `--cap-drop ALL`,
resource limits) provide a safe environment for running generated tests. The git-agent service
on the Mac Studio can delegate test execution to the Mac Pro via a simple HTTP call, keeping
the two concerns separate.

---

## 6. Configuration

### 6.1 git-agent `application.properties`

```properties
server.port=8082
spring.application.name=git-agent

# MCP server identity (advertised in listTools response)
mcp.server.http=true
mcp.server.name=git-agent
mcp.server.version=0.0.1

# Ollama — Coder and Planner on localhost (M2 Ultra, co-located)
ollama.base-url=http://localhost:11434
ollama.planner-model=qwen3:235b-a22b
ollama.planner-num-ctx=32768
ollama.coder-model=qwen2.5-coder:32b
ollama.coder-num-ctx=32768
ollama.timeout=PT10M

# Ollama — Critics on M2 Max (remote; upgraded from qwen2.5:7b)
ollama.critic-base-url=http://10.0.1.247:11434
ollama.critic-model=qwen2.5:32b
ollama.critic-num-ctx=8192

# Git workspace
git-agent.workspace=/opt/git-agent
git-agent.ssh-key=/home/brian/.ssh/id_git_agent

# Git commit identity (used for all write-back tool commits)
git-agent.commit-name=git-agent
git-agent.commit-email=git-agent@local

# Repo name → SSH URL mapping
# gitserver resolves via ~/.ssh/config Host alias → studio.blantz.net
git-agent.repos.Ai-router=git@gitserver:brian/Ai-router.git
git-agent.repos.ingest-watcher=git@gitserver:brian/ingest-watcher.git
```

### 6.2 Ai-Router `application.properties` additions

```properties
# git-agent MCP server — HTTP endpoint mode (mcpclient mcp.http.servers[*] block)
mcp.http.servers[0].name=git-agent
mcp.http.servers[0].url=http://<ULTRA_IP>:8082
mcp.http.servers[0].timeout-seconds=600
```

---

## 7. Spring Boot Project Structure

```
git-agent/
├── build.gradle
│     Spring Boot 3.5.x
│     net.blantz:mcpserver          ← MCP server library (same as router)
│     langchain4j-ollama           ← Ollama chat model
│     spring-boot-starter-web
│     spring-boot-starter-actuator
│
└── src/main/java/net/blantz/gitagent/
    ├── GitAgentApplication.java
    ├── config/
    │   ├── GitAgentProperties.java  @ConfigurationProperties(prefix="git-agent"); workspace, sshKey, repos map, commitName, commitEmail
    │   └── OllamaConfig.java        OllamaChatModel beans (planner, coder, critic1, critic2)
    ├── git/
    │   ├── GitWorkspace.java        bare clone cache, worktree create/remove, proposal branch create/push
    │   └── GitRunner.java           ProcessBuilder wrapper; injects GIT_SSH_COMMAND + commit identity env vars
    ├── tools/
    │   ├── ReviewFileTool.java          review_file — read-only, single file
    │   ├── AddUnitTestsTool.java        add_unit_tests — write-back, file/dir/repo scope, skips existing tests
    │   ├── FixIssueTool.java            fix_issue — write-back, single file, takes ref + description
    │   ├── DocumentFileTool.java        document_file — write-back, file/dir scope
    │   ├── DeepCodeReviewTool.java      deep_code_review — read-only, file/dir/repo scope
    │   └── GenerateWithPlanTool.java    generate_with_plan — write-back; plan → sanity check (1 revision) →
    │                                    coder → critics → acceptance agent (max 2 retries) → commit
    ├── util/
    │   └── FileWalker.java          resolveJavaFiles(treeDir, path); repoRelativePath; skips src/test/
    └── mcp/
        └── GitAgentMcpTools.java   implements McpToolProvider; registers all six tools
```

---

## 8. Phased Implementation

| Phase | Deliverable | Status |
|---|---|---|
| 1 | Service scaffold, SSH git access, `review_file` (worktree checkout, 32b coder) | ✅ Done |
| 2 | `document_file` — write-back, file/dir scope via FileWalker | ✅ Done |
| 3 | `add_unit_tests` — write-back, file/dir/repo scope, skip existing tests | ✅ Done |
| 4 | `fix_issue` — write-back, single file + description | ✅ Done |
| 5 | `deep_code_review` — read-only, file/dir/repo scope | ✅ Done |
| 6 | `generate_with_plan` — planner → coder → critics → proposal branch (basic pipeline) | ✅ Done |
| 6a | `generate_with_plan` enhanced — plan sanity check + acceptance agent feedback loop (max 2 coder retries) | Pending |
| 7+8 | Remove replaced tools from router **and** deploy git-agent to M2 Ultra in the same release — do not deploy one without the other to avoid duplicate tool names under `mcp__private-cluster__`. Steps: (1) remove from router, build+deploy router, (2) set up `/opt/git-agent/` workspace and SSH key on the Ultra, deploy git-agent JAR, start service, (3) add `mcp.http.servers[0]` entry to router `mcp.properties` pointing at `<ULTRA_IP>:8082`, redeploy router. | Pending |
| 9 | Build step in fix/test loops (compile + test, Coder retry on failure) | Future — after Phase 8 stable |
| 10 | Sandboxed test execution via Mac Pro | Future — after Phase 9 stable |

---

## 9. Relation to Existing Router Tools

| Tool | Location | Stays or replaced? |
|---|---|---|
| `review_file` (router) | `ClusterMcpTools.java` in Ai-Router | **Replaced** by git-agent `review_file`. Router version passes raw pasted content; git-agent version checks out a worktree so Coder and Critics have proper file context. Remove from router after Phase 8 smoke-test passes. |
| `deep_code_review` (router) | `ClusterMcpTools.java` in Ai-Router | **Replaced** by git-agent `deep_code_review` (Section 4.5). Router version fails on large inputs due to paste-based context limits; git-agent version processes files individually from a worktree and scales to directory or full-repo scope. Remove from router after Phase 8 smoke-test passes. |
| `review_directory` | `ClusterMcpTools.java` in Ai-Router | **Replaced** by git-agent `deep_code_review` (Section 4.5), which handles file, directory, and whole-repo scope via git ref. Remove from router after Phase 8 smoke-test passes. |
| `generate_with_plan` (router) | `ClusterMcpTools.java` in Ai-Router | **Replaced** by git-agent `generate_with_plan` (Section 4.6). Router version returns plain text; git-agent version commits output to a proposal branch. Remove from router after Phase 8 smoke-test passes. |

### Removing the replaced tools from the router (Phase 7)

In `ClusterMcpTools.java` (`src/main/java/net/blantz/airouter/utils/ClusterMcpTools.java`):

1. Delete the four `ToolDefinition.of(...)` blocks for `review_file`, `review_directory`,
   `deep_code_review`, and `generate_with_plan` from the `internal` list in the constructor.
2. Delete the four corresponding `case` arms from the `dispatch()` switch statement that
   builds a keyword string for prompt detection (`"Please review file: ..."`, etc.).
3. Delete the now-unused `ReviewFileTool`, `ReviewDirectoryTool`, `DeepCodeReviewTool`, and
   `GenerateWithPlanTool` classes from `src/main/java/net/blantz/airouter/tools/`.
4. Remove any unused imports from `ClusterMcpTools.java`.
5. Build and verify: `./gradlew build -x test`

`generate_image` and `web_search` are unaffected — leave them in place.

The router's `PromptClassifier` requires no changes. Git-agent tool calls arrive as MCP
`tools/call` requests after Claude Code matches the tool description — the classifier is
bypassed for MCP calls entirely (MCP detection runs before classification in `ClusterService`).
