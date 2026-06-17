# `generate_with_plan` Enhancement — Proposed Changes Preview

*Review this document before changes are applied to `AI_Agentic_Router.md` and `Git_Agent_MCP_Design.md`.*

---

## Summary of Changes

| Document | Section | Change |
|---|---|---|
| `AI_Agentic_Router.md` | Git-Aware Code Tools → `generate_with_plan` | Replace one-line description with enhanced pipeline description |
| `Git_Agent_MCP_Design.md` | Section 4.6 `generate_with_plan` | Full rewrite — plan sanity check + acceptance agent feedback loop |
| `Git_Agent_MCP_Design.md` | Section 7 Project Structure | Add `PlanSanityCheck` and `AcceptanceStep` notes to `GenerateWithPlanTool.java` entry |
| `Git_Agent_MCP_Design.md` | Section 8 Phased Implementation | Update Phase 6 entry to reflect enhanced pipeline |

---

## Change 1 — `AI_Agentic_Router.md`: `generate_with_plan` description

### Before
> **`generate_with_plan` (git ref)** — full planning + generation pipeline with results committed to a proposal branch. Accepts a target filepath to create or replace.

### After
> **`generate_with_plan` (git ref)** — multi-stage planning and generation pipeline with results committed to a proposal branch. Accepts a target filepath to create or replace.
>
> The pipeline runs in four stages: (1) PlannerAgent produces a numbered implementation plan; (2) a plan sanity check verifies the plan fully covers the original request, with one revision pass back to the planner if gaps are found; (3) CoderAgent implements the final plan and both Critics review the diff in parallel; (4) an Acceptance Agent (StrongAgent in reasoning mode) reviews the original description, the plan, the diff, and the critic findings — it classifies critic findings as blockers vs. suggestions and returns a verdict of ACCEPT or REWORK. On REWORK, a synthesised, actionable feedback prompt goes back to the Coder (up to two retries). On ACCEPT, or when retries are exhausted, the best result is committed to a proposal branch.

---

## Change 2 — `Git_Agent_MCP_Design.md`: Section 4.6 full rewrite

### Before (current Section 4.6)

```
### 4.6 `generate_with_plan`

**Purpose:** Full multi-agent code generation that writes its output to a proposal branch.
The router's `generate_with_plan` returns generated code as plain text; this version commits
the result to a reviewable branch so the user can accept or discard it with a single git
command instead of copy-pasting from the chat.

**Input parameters:**

| Parameter | Type | Description |
|---|---|---|
| `ref` | string | `repo:branch:filepath` — target file to create or replace |
| `description` | string | Plain-English description of what to implement |

**Output:** Proposal branch name, commit SHA, implementation plan, and generated code.

Proposal branch: git-agent/generate-with-plan/{branch}/{timestamp}

Accept:  git merge git-agent/generate-with-plan/{branch}/{timestamp}
Discard: git push origin --delete git-agent/generate-with-plan/{branch}/{timestamp}

**Pipeline:**

1. git fetch origin                         → update bare clone cache
2. git checkout -b git-agent/generate-with-plan/{branch}/{timestamp} {branch}
                                            → create proposal branch from source
3. Checkout proposal branch into local working directory
4. git show {branch}:{filepath} if exists  → existing file content (context only)
5. Planner (qwen3:235b-a22b)
   Prompt: "Break down this feature into a clear, numbered implementation plan: {description}"
   → numbered plan
6. Coder (qwen2.5-coder:32b, numCtx=32768)
   Prompt: "Implement the following plan step by step: {plan}
            Target file: {filepath}. Output only the file content — no explanation."
   → generated file content
7. Critic 1 (qwen2.5:32b, → M2 Max)                  ─┐
   "Review this generated code for correctness bugs,    │ parallel
    logic errors"                                       │
                                                        │
   Critic 2 (qwen2.5:32b, → M2 Max)                   ─┘
   "Review this generated code for design quality,
    SOLID/DRY, security, perf"
8. Write generated file to working directory (creating path if needed)
9. git add {filepath}
10. git commit -m "Implement: {description} [git-agent]"
11. git push origin git-agent/generate-with-plan/{branch}/{timestamp}
12. Delete local working directory          ← source branch untouched
13. Return: proposal branch name + commit SHA + plan + generated code + critic reports
```

### After (proposed Section 4.6)

```
### 4.6 `generate_with_plan`

**Purpose:** Full multi-stage code generation that commits results to a proposal branch.
Adds a plan sanity check before coding begins and an acceptance feedback loop after review,
so the committed result is verified against the original requirement before the user ever
sees it.

**Input parameters:**

| Parameter | Type | Description |
|---|---|---|
| `ref` | string | `repo:branch:filepath` — target file to create or replace |
| `description` | string | Plain-English description of what to implement |

**Output:** Proposal branch name, commit SHA, final plan, acceptance verdict, and classified
critic findings (blockers vs. suggestions). A warning is included if the result was committed
after exhausting retries.

Proposal branch: git-agent/generate-with-plan/{branch}/{timestamp}

Accept:  git merge git-agent/generate-with-plan/{branch}/{timestamp}
Discard: git push origin --delete git-agent/generate-with-plan/{branch}/{timestamp}

---

**Pipeline overview:**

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

---

**Detailed pipeline:**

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
   → response: "APPROVED" | list of gaps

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
            {feedback if attempt > 1: 'A previous attempt was rejected. Address these
            specific issues: {acceptance_feedback}'}"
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
        blockers: [...],       // critic findings classified as blocking
        suggestions: [...],    // critic findings classified as non-blocking
        verdict: "ACCEPT" | "REWORK",
        feedback: "..."        // populated only on REWORK; actionable coder instructions
      }

    If verdict == "ACCEPT":
      → proceed to commit (step 11)

    If verdict == "REWORK" and attempts_remaining > 0:
      → acceptance_feedback = response.feedback
      → restore {workDir}/{filepath} to original content
      → decrement attempts_remaining
      → go to step 7 (Coder)

    If verdict == "REWORK" and attempts_remaining == 0:
      → commit with warning (step 11); note max retries in return value

// ── Commit ───────────────────────────────────────────────────────────────────

11. git add {filepath}
12. git commit -m "Implement: {description} [git-agent]"
    (or: "Implement: {description} [git-agent][max-retries]" if exhausted)
13. git push origin git-agent/generate-with-plan/{branch}/{timestamp}
14. Delete local working directory              ← source branch untouched

15. Return:
    - proposal branch name + commit SHA
    - final_plan
    - acceptance verdict + number of coder attempts
    - blockers list (critic findings that were blocking)
    - suggestions list (critic findings that were non-blocking)
    - warning (if max retries reached without ACCEPT verdict)
```

**Context window note:** The acceptance agent prompt assembles description + plan + diff +
two critic outputs. For large files this can approach the 32k context limit. The diff rather
than full file content is used throughout to keep the prompt compact. If the acceptance
prompt exceeds context, diff is truncated to the first 8k chars with a note.
```

---

## Change 3 — `Git_Agent_MCP_Design.md`: Section 7 project structure

### Before
```
│   └── GenerateWithPlanTool.java    generate_with_plan — write-back, planner → coder → critics → commit
```

### After
```
│   └── GenerateWithPlanTool.java    generate_with_plan — write-back; plan → sanity check (1 revision) →
│                                    coder → critics → acceptance agent (max 2 retries) → commit
```

---

## Change 4 — `Git_Agent_MCP_Design.md`: Section 8 Phase 6 entry

### Before
```
| 6 | `generate_with_plan` — planner → coder → critics → proposal branch | ✅ Done |
```

### After
```
| 6 | `generate_with_plan` — planner → coder → critics → proposal branch (basic pipeline) | ✅ Done |
| 6a | `generate_with_plan` enhanced — plan sanity check + acceptance agent feedback loop (max 2 coder retries) | Pending |
```

---

## Notes

- **No new agent beans required.** Plan sanity check and acceptance agent both use direct `OllamaChatModel` calls within `GenerateWithPlanTool.java`, the same pattern `GenerateImageTool` uses for image calls. This avoids adding more `@AiService` interfaces and keeps the logic self-contained in the tool class.
- **Plan sanity check uses the same model as the planner** (`qwen3:235b-a22b`) because it's a reasoning task, not a code task. Same endpoint, no extra model swap on the Ultra.
- **Acceptance agent also uses `qwen3:235b-a22b`** for the same reason — it needs to reason about whether code matches intent, not generate code.
- **Max 3 total coder attempts** (initial + 2 retries). The acceptance agent sees fresh critic output on each attempt since the diff changes with each coder pass.
- **Plan sanity check is one-shot** — one revision pass maximum. If the revised plan still has gaps the acceptance agent will catch implementation problems downstream. No plan refinement loop.
