# Plugins

A plugin bundles, under one name, an optional MCP tool connection and an optional skill. Plugins
are static and startup-only — configure them, restart, done. No hot reload, no admin endpoints.

## Layout

```
src/main/resources/plugins/
├── weather-plugin/
│   └── SKILL.md              # optional
└── weather-plugin.jar         # optional — SIBLING of the skill directory, not nested inside it
```

**The jar must sit next to the skill directory, not inside it.** `SkillRegistry`'s loader groups
resources under `plugins/**` by first path segment; a flat file like `plugins/weather-plugin.jar`
(no subdirectory) has no slash in its path relative to `plugins/` and is silently skipped by the
skill loader. If you nest the jar inside `plugins/weather-plugin/`, the loader will instead try to
read it as a UTF-8 skill resource, which is wrong (and wasteful, though not fatal).

**Don't override `name:` in a plugin's `SKILL.md` front matter.** Let it default to the directory
name. `plugins.properties`'s `entries[*].name`, the plugin's directory name, and its skill's name
must all match — that's how `SkillRegistry` knows which plugin a skill belongs to (for the
`plugins.entries[*].name` whitelist check) and how `skills.properties`'s `disabled-plugins[*]`
knows what to exclude.

## Wiring a new plugin

1. Drop `SKILL.md` (+ any bundled resources) under `plugins/<name>/`, and/or drop a stdio jar at
   `plugins/<name>.jar` (built with `com.lantz:mcpserver`, stdio transport — same shape as
   `src/main/resources/mcp/*.jar`).
2. Add an entry in `plugins.properties`:
   ```properties
   plugins.entries[0].name=<name>
   plugins.entries[0].stdio-jar=plugins/<name>.jar
   # or: plugins.entries[0].mcp-url=https://...
   ```
   A plugin's skill only loads if a matching entry exists here — directory presence alone is not
   enough (`plugins.properties` is the authoritative "what's installed" list).
3. Optionally disable just the skill or just the tools independently in `skills.properties` /
   `plugins.properties`'s `enabled` flag — see those files' own comments.

See `../../../CLAUDE.md`'s "Plugins" section for the full picture (Skills vs. plugins vs.
`mcp.properties`, and why they're three separate mechanisms rather than one).
