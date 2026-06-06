# Claude Code + External MCP Servers — Implementation Notes

Observations, quirks, and required workarounds discovered while integrating the
`private-cluster` HTTP MCP server and `mcpsample` stdio MCP server into Claude Code.
Everything here was learned through direct testing; none of it is documented clearly
by Anthropic.

---

## 1. Tools vs. Prompts — Two Separate Mechanisms

Claude Code has two distinct ways MCP servers surface capabilities:

| Mechanism | Claude Code calls | Result |
|---|---|---|
| **Tools** (`tools/list` + `tools/call`) | When the AI decides to use them | Included in `tools[]` of every `/v1/messages` request |
| **Prompts** (`prompts/list` + `prompts/get`) | When the user types `/mcp__server__name` | Registered as slash commands in the Claude Code palette |

**These are completely independent.** Implementing only `tools/list` gives you
AI-mediated tool calls but NO user-facing slash commands. To get slash commands you
must also implement `prompts/list` and `prompts/get`, and advertise the `prompts`
capability in the `initialize` response:

```json
{
  "capabilities": {
    "tools": {},
    "prompts": {}
  }
}
```

Without `"prompts": {}` in capabilities, Claude Code never calls `prompts/list` and
no slash commands appear — regardless of transport type.

---

## 2. HTTP Transport Gets Slash Commands (With Prompts Implemented)

Claude Code documentation implies slash commands only work with stdio servers. In
practice, HTTP transport servers also get slash commands once `prompts/list` is
implemented and the `prompts` capability is declared. The server transport type does
not matter — the capability declaration does.

---

## 3. Tool Namespace Format: `mcp__serverKey__toolName`

When Claude Code includes MCP tools in a `/v1/messages` request, and when it emits
`tool_use` blocks, the tool name is **namespaced**:

```
mcp__private-cluster__generate_image
```

Where `private-cluster` is the key in `~/.claude.json` `mcpServers`, NOT the server's
own `mcpServerName()`. A router that detects and re-emits `tool_use` blocks must use
this qualified name, not the bare tool name, or Claude Code will not match the response
to its registered tool catalog and will suppress the tool call entirely.

When Claude Code calls `POST /mcp tools/call`, it sends the **bare** tool name
(`generate_image`), not the qualified name. The MCP server receives the short name.

---

## 4. Two Parallel `/v1/messages` Requests Per Prompt

Claude Code routinely sends **two parallel** `/v1/messages` requests for the same
prompt. A router acting as the Anthropic API must handle this:

- Both requests must return the **same** `tool_use` block with the **same** `tool_id`.
- Claude Code deduplicates by `tool_id` and fires the MCP tool exactly once.
- If the second request returns a different `stop_reason` (e.g. `end_turn`), Claude Code
  treats that response as authoritative and discards the first, causing the tool to never
  be invoked.

Similarly, both parallel requests receive the `tool_result` follow-up. The second one
must be deduplicated (return an empty message) to avoid double-narration.

---

## 5. Tool Search Is Disabled With a Custom `ANTHROPIC_BASE_URL`

From Claude Code docs:

> Tool search is disabled when `ANTHROPIC_BASE_URL` points to a non-first-party host,
> since most proxies do not forward `tool_reference` blocks.

This means Claude Code falls back to `WaitForMcpServers` for tool loading instead of
the default deferred `ToolSearch` mechanism. Set `ENABLE_TOOL_SEARCH=true` explicitly
to override, but only if your proxy/router forwards `tool_reference` blocks.

---

## 6. Slash Command Tag Injection

When Claude Code fires an MCP prompt slash command (e.g.
`/mcp__private-cluster__get_weather_forecast Tampa, FL`), it injects metadata tags
into the user message sent to the AI:

```
<command-name>mcp__private-cluster__get_weather_forecast</command-name>
<command-message>mcp__private-cluster__get_weather_forecast</command-message>
<command-args>Tampa, FL</command-args>
```

Critical observations:

| Tag | Content | How to handle |
|---|---|---|
| `<command-name>` | Qualified tool name, may have a leading `/` | Strip tag + content; use content only for extracting the bare tool name |
| `<command-message>` | **The command identifier again** (NOT the `buildPromptMessage` output) | Strip tag + content entirely |
| `<command-args>` | **The actual user argument** ("Tampa, FL") | Strip tags only; **preserve the content** |

`<command-message>` does **not** contain the text returned by `prompts/get`. It is
the raw command name string. Do not use it as the prompt for argument extraction.

The argument for the MCP tool comes exclusively from `<command-args>`. This is the
value that should be used as the prompt for parameter extraction (e.g. location parsing
for weather tools).

---

## 7. Multi-Word Inline Slash Command Arguments Fail

When a user types a multi-word argument inline:

```
/mcp__private-cluster__get_weather_forecast the weather tomorrow in Tampa, FL
```

Claude Code may fail to parse the multi-word argument and instead injects:

```
<local-command-stdout>Unknown command: /mcp__private-cluster__get_weather_forecast</local-command-stdout>
```

The argument `"the weather tomorrow in Tampa, FL"` is **not** placed in `<command-args>`.
However, the original slash command text IS still present in the raw message as a plain
text line before the tag:

```
/mcp__private-cluster__get_weather_forecast the weather tomorrow in Tampa, FL
<local-command-stdout>Unknown command: /mcp__private-cluster__get_weather_forecast</local-command-stdout>
```

A router handling this case must:
1. Detect the tool name from the `Unknown command` text in `<local-command-stdout>`
2. Extract the argument from the plain-text slash command line (everything after the tool name)
3. Strip `<local-command-stdout>` content normally (it should not reach the AI)

Single-token arguments (e.g. "Tampa") or short arguments (e.g. "Tampa, FL") work
reliably with inline invocation. For natural-language arguments, the form-based
invocation (type `/command`, let Claude Code show the parameter form, fill it in) is
more reliable.

---

## 8. `prompts/get` Message vs. `<command-args>`

When Claude Code calls `prompts/get`, the response `messages[0].content.text` is the
text we build in `buildPromptMessage`. Claude Code may send this text to the AI in
different ways depending on the invocation:

- **Form-based invocation**: `<command-args>` contains the user's typed value;
  `buildPromptMessage` output may appear as plain text outside any tag.
- **Inline invocation (successful)**: `<command-args>` contains the parsed argument;
  `buildPromptMessage` output may appear in `<command-message>` (as the identifier).
- **Inline invocation (failed / "Unknown command")**: No `<command-args>` tag; only
  the `<local-command-stdout>` failure tag and the raw command line text.

Because `<command-message>` holds the command identifier (not our prompt template),
and because `<command-args>` may or may not be present, the router must check in
priority order:

```
1. <command-args> content  →  use directly
2. Inline slash-command text (arg after tool name)  →  extract from command line
3. stripSystemReminders(rawPrompt)  →  fallback for natural-language prompts
```

---

## 9. `buildPromptMessage` Text and Argument Extraction Interaction

The text returned by `prompts/get` (our `buildPromptMessage` output, e.g.
`"Weather forecast for Tampa, FL"`) can appear as **plain text** in the message
alongside `<command-args>` content. If both are present, the combined stripped
text is multi-line:

```
Weather forecast for Tampa, FL
Tampa, FL
```

Argument extraction regexes using `\s` in character classes will span this newline,
capturing the full multi-line string as the "location" instead of just `"Tampa, FL"`.

**Fix**: use `[ \t]` (literal space + tab) instead of `\s` in location-extraction
character classes so the regex stops at newlines. Also strip to the first line of
any multi-line prompt before parsing.

---

## 10. The `initialize` Response Must Be Deployed Before Slash Commands Appear

Claude Code calls `initialize` **once at session startup** and caches the capabilities.
If a server is updated to add `prompts` capability after Claude Code has already
connected, the slash commands will not appear until Claude Code is restarted. The
updated JAR must be deployed and the router restarted **before** restarting Claude Code.

---

## 11. Summary of Tag Handling in `stripSystemReminders`

| Tag | Treatment |
|---|---|
| `<system-reminder>` | Strip tag + content entirely |
| `<command-name>` | Strip tag + content entirely |
| `<command-message>` | Strip tag + content entirely |
| `<command-args>` | **Strip tags only; preserve content** (this IS the user's argument) |
| `<local-command-stdout>` | Strip tag + content entirely |
| `<local-command-stderr>` | Strip tag + content entirely |
| `<session>` | **Strip tags only; preserve content** (wraps the actual user message) |

---

## 12. Natural Language vs. Slash Command Narration

When the router narrates a tool result back to the user via qwen2.5:7b, the
"original question" extracted from the conversation may be:

- A natural-language question ("What is the weather in Tampa?") — well-suited for narration
- A bare location ("Tampa, FL") — qwen2.5:7b may ask for clarification instead of narrating
- A slash-command line ("/mcp__...__get_weather_forecast Tampa, FL") — confusing without cleanup

Required handling:
- Strip the `mcp__...__tool ` prefix from the question before narration
- For bare locations with no weather keywords, enrich with context:
  `"What is the weather in Tampa, FL?"` — only when the tool result is clearly weather data

---

## 13. MCP Server Registration Location

Claude Code stores MCP server configuration in **`~/.claude.json`** (not
`~/.claude/settings.json`). The format is:

```json
{
  "mcpServers": {
    "private-cluster": {
      "type": "http",
      "url": "http://10.0.1.251:8080/mcp",
      "timeout": 600000
    }
  }
}
```

`type: "http"` is the Streamable HTTP transport. `type: "stdio"` launches a local
subprocess. Per-project or user-scoped servers can also be stored here; see Claude
Code settings documentation for scope details.
