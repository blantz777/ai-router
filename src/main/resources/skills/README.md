# Agent Skills

Drop **Agent Skills** here. Each skill is a subdirectory containing a `SKILL.md` file. On startup,
`SkillRegistry` loads every `skills/<name>/SKILL.md` on the classpath. `SkillMatcher` appends a
matching skill's instructions after a local-chat prompt (named in the prompt, or MiniLM similarity
to `name: description` ≥ `skills.inject.min-score`), and an `activate_skill` tool lets an MCP
client pull a skill's full instructions on demand.

> This `README.md` is **not** a skill (no `SKILL.md`), so it is ignored by the loader. With no
> skills present the feature is dormant: nothing is injected and there is no `activate_skill` tool.
> Bundled: `increase-code-coverage`.

## Two copies — change both

**Skills live in two places — change both.** A skill git-agent uses is a copy:
`Ai-router/src/main/resources/skills/<name>/SKILL.md` (router chat) and
`git-agent/src/main/resources/skills/<name>/SKILL.md` (git-agent tool prompts). A change in one
location must be made in the other in the same change (`diff -r` the two `skills/<name>` folders to
check). Today: `increase-code-coverage`, copied from `~/.claude/skills/increase-code-coverage`.

## Layout

```
skills/
├── README.md                  ← this file (ignored)
├── docx/
│   ├── SKILL.md               ← required: front matter + instructions
│   └── references/
│       └── tracked-changes.md ← optional bundled resource
└── incident-response/
    └── SKILL.md
```

Files alongside `SKILL.md` (except a `scripts/` subdirectory) load as bundled resources, listed to
the model after activation.

## `SKILL.md` format

```markdown
---
name: incident-response
description: Step-by-step runbook for diagnosing and resolving production incidents
---
When a production alert fires:
1. Identify the affected service from the alert.
2. Summarise the most recent error logs.
3. Propose the smallest safe mitigation, then the root-cause fix.
```

- **`name`** — unique identifier the model passes to `activate_skill` (defaults to the directory
  name if omitted).
- **`description`** — one line shown in the catalogue so the model knows when to use the skill.
- **body** — the full instructions revealed only when the skill is activated.

## Adding a skill

1. Create `skills/<your-skill>/SKILL.md` with the front matter and instructions above.
2. Restart the router. `SkillRegistry` logs the loaded skill count on startup.

## Configuration

- `skills.base-path` (default `skills`) — classpath base directory to scan.

## Why not the official module

The classes under `net.blantz.airouter.skills.override` are a permanent divergence from
`dev.langchain4j.skills.*`, which rejects a `SKILL.md` without front matter, throws on zero skills
and has a different integration model; see "Agent Skills" in the router's `CLAUDE.md`.
