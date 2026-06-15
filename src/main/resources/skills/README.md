# Agent Skills

Drop **Agent Skills** here. Each skill is a subdirectory containing a `SKILL.md` file. On startup,
`SkillRegistry` loads every `skills/<name>/SKILL.md` on the classpath; the catalogue (name +
description) is injected into the chat system prompt, and an `activate_skill` tool lets the model
pull a skill's full instructions on demand.

> This `README.md` is **not** a skill (no `SKILL.md`), so it is ignored by the loader. With no
> skills present the feature is dormant: no catalogue text and no `activate_skill` tool.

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

## Upgrading to the official module

This is a lightweight implementation against LangChain4j 1.0.0. The classes under
`com.lantz.airouter.skills.override` mirror `dev.langchain4j.skills.*` (`Skill`, `SkillResource`,
`Skills`, `ClassPathSkillLoader`). When the project moves to LangChain4j 1.11.x, swap those imports
for the official module and delete the `override` package; the `SKILL.md` format is identical.
