# Client connection settings

Reference for the router, moved out of `CLAUDE.md` (Ai-router#46). A section named in quotes
that isn't in this file is found through the table "Reference by topic" in `CLAUDE.md`.

## Client connection settings

Every client: a request body over `router.max-request-bytes` (64 MB) is refused with 413 and a JSON
error (`config/RequestSizeFilter`, Ai-router#43); a chunked one fails once it passes the cap.

**Claude Code:**
```bash
export ANTHROPIC_BASE_URL=http://defiant.blantz.net:8080
export ANTHROPIC_API_KEY=local
export ANTHROPIC_MODEL=claude-sonnet-5-5   # any claude-* routes to FastAgent
```

**Continue.dev** (`~/.continue/config.json`):
```json
{
  "models": [{
    "title": "Private Cluster",
    "provider": "openai",
    "model": "auto",
    "apiBase": "http://defiant.blantz.net:8080/v1",
    "apiKey": "local"
  }]
}
```

**OpenWebUI:** Set Ollama Base URL to `http://defiant.blantz.net:8080`, default model `auto`.

**Ollama CLI:** Go's URL resolver strips the `/ollama` path prefix, so use the bare host:
```bash
OLLAMA_HOST=http://defiant.blantz.net:8080 ollama list
OLLAMA_HOST=http://defiant.blantz.net:8080 ollama run auto
```

**React / React Native:**
```js
const client = new OpenAI({
  baseURL: 'http://defiant.blantz.net:8080/v1',
  apiKey: 'local',
  dangerouslyAllowBrowser: true,
});
// Include X-Session-Id header for memory continuity
```
