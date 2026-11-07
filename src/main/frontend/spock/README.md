# Spock

An AI chat app for any OpenAI-compatible provider — OpenAI, Groq, Ollama, or a custom
endpoint. Warm editorial styling, streaming responses, markdown + syntax highlighting,
image attachments, and per-response timing.

Plain React 18 + Vite. No backend: the browser talks to your provider directly.

## Getting started

```bash
npm install
npm run dev          # http://localhost:5173
```

```bash
npm run build        # static bundle in dist/
npm run preview      # serve the built bundle locally
```

`dist/` is fully static — deploy it to nginx, Caddy, Netlify, GitHub Pages, S3, anything.

## Configuring a provider

Open **Settings** in the sidebar and pick a provider:

| Provider | Base URL | API key |
| --- | --- | --- |
| OpenAI | `https://api.openai.com/v1` | required |
| Groq | `https://api.groq.com/openai/v1` | required |
| Ollama | `http://localhost:11434/v1` | not required |
| Custom | anything OpenAI-compatible | usually required |

**Fetch list** pulls live models from the provider's `/models` endpoint. Settings and
conversations persist in `localStorage` (`spock.settings`, `spock.conversations`).

## Prompt history

In the message box, **↑** recalls the previous prompt you sent and **↓** steps forward again,
back to whatever you were typing; **Esc** returns to it directly. A recalled prompt can be
edited before you send it. ↑ only acts with the cursor on the first line and ↓ on the last, so
the arrows still move around a multi-line prompt. ↑ starts with the open conversation's own
prompts, then continues into earlier ones from other conversations; picking a conversation or
starting a new chat puts the cursor back in the message box. The last 100 sent prompts persist
in `localStorage` (`spock.promptHistory`).

### CORS

Requests go straight from the browser to the provider, so the provider must allow
browser origins. OpenAI and Groq do. For Ollama, start it with:

```bash
OLLAMA_ORIGINS=* ollama serve
```

A locked-down custom endpoint may need a small reverse proxy that adds CORS headers.

Your API key never leaves the browser except in the `Authorization` header sent to the
provider you configured.

## Project layout

```
index.html            entry document + Google Fonts
public/spock-logo.png  logo (sidebar, empty state, favicon)
src/main.jsx          React root
src/App.jsx           the whole app — state, streaming, all UI
src/providers.js      provider presets, defaults, formatters
src/styles.css        markdown/code theme, scrollbars, animations, hover states
```

`App.jsx` is one class component. Its regions are commented: lifecycle, helpers,
navigation, composer, streaming, settings & model, renders.

## Behavior options

Defaults live in `App.defaultProps` (`src/App.jsx`) — pass them to `<App />` in
`main.jsx` to override:

| Prop | Default | Effect |
| --- | --- | --- |
| `systemPrompt` | `''` | Prepended as a `system` message on every request |
| `temperature` | `0.7` | Sampling temperature |
| `enterToSend` | `true` | `true`: Enter sends, Shift+Enter newline. `false`: Enter newline, Cmd/Ctrl+Enter sends |

```jsx
<App systemPrompt="You are Spock. Answer with logic." temperature={0.4} />
```

## How streaming works

`stream()` POSTs to `/chat/completions` with `stream: true`, reads the response body
with a `ReadableStream` reader, and parses SSE `data:` lines, appending each
`choices[0].delta.content` to the trailing assistant message. `stream_options.include_usage`
supplies the token counts shown in the header. An `AbortController` backs the stop
button. Providers that ignore `stream: true` fall back to a single JSON completion.

Elapsed time ticks every 100ms during a response and is stored on the message as
`duration` when it finishes.

## Notes

- Images are sent as base64 data URLs in the OpenAI `image_url` content-part format,
  so the configured model needs vision support.
- Editing a user message truncates the conversation at that point and re-requests.
- `marked` output is sanitized with DOMPurify before rendering.
