# Mealie Recipe Generator Integration

The Mealie recipe generator is a feature embedded in Ai-router that lets you generate
AI-written recipes (via Claude) and save them directly to your self-hosted
[Mealie](https://mealie.io) instance. It is fully optional — the entire feature is
controlled by a single property and adds zero overhead when disabled.

---

## Architecture

```
Browser → GET /mealie            → MealieUiController → static/mealie/index.html
Browser → POST /mealie/api/**    → RecipeController
                                      ├─→ RecipeAnthropicService → api.anthropic.com
                                      └─→ MealieService          → synology.blantz.net:9925
```

All backend classes live in `com.lantz.airouter.mealie` and are only instantiated when
`mealie.enabled=true`. The React frontend is served as static content from
`src/main/resources/static/mealie/`; its source lives in `src/main/frontend/mealie/`.

### Backend classes

| Class | Role |
|---|---|
| `MealieConfig` | `@Configuration` — registers `MealieProperties` via `@EnableConfigurationProperties`, gated by `@ConditionalOnProperty` |
| `MealieProperties` | Binds all `mealie.*` properties |
| `RecipeAnthropicService` | Calls `POST https://api.anthropic.com/v1/messages`; returns raw recipe JSON |
| `MealieService` | Calls Mealie REST API to create/patch recipes and import from URL |
| `RecipeController` | Exposes `POST /mealie/api/{generate,import-url,save}` |
| `MealieUiController` | `GET /mealie` and `/mealie/` → forwards to `mealie/index.html` |

### HTTP client

All outbound HTTP (Anthropic API, Mealie API) uses `java.net.http.HttpClient` — the same
pattern used throughout Ai-router. No WebFlux/WebClient dependency is needed.

---

## Configuration

All settings live in `src/main/resources/mealie.properties`.

```properties
# Set to true to activate all mealie routes and beans
mealie.enabled=false

# Your Mealie instance
mealie.base-url=http://synology.blantz.net:9925
mealie.token=<mealie-long-lived-api-token>

# Anthropic API — reads ANTHROPIC_API_KEY env var by default
mealie.anthropic-api-key=${ANTHROPIC_API_KEY:}
mealie.anthropic-model=brainiac
mealie.anthropic-max-tokens=2000
```

### Video links and on-screen text (`yt-dlp`, `ffmpeg`, vision model)

The **From Video** tab accepts either a file or a link. Links are downloaded on the router host
with [`yt-dlp`](https://github.com/yt-dlp/yt-dlp) (`brew install yt-dlp ffmpeg`), as video capped at
720p. Each video then goes through three sources, all fed to the recipe prompt:

1. **Speech** — Whisper with `vad_filter=true`. Without it, music-only reels produce hallucinated
   "lyrics" (one Facebook reel came back as a Russian singer's name, twice).
2. **On-screen text** — `VideoFrameService` samples frames with `ffmpeg` (one per second, fewer for
   long videos, capped at `mealie.max-frames`) and sends them in batches of
   `mealie.frames-per-batch` to the router's `vision` alias (qwen3.6 on the M2 Max) to transcribe
   text overlays and visible ingredients. Many reels show the whole recipe this way. One call with
   ~40 frames garbled text and skipped overlays in testing; batches of ~10 read everything. This
   step is best-effort: if ffmpeg or the vision model fails, the import continues without it.
3. **Caption** (links only) — the post text, which sometimes lists the recipe.

A ~40 s music-only reel takes roughly 2–2½ minutes end to end (about 50 s of that is the vision
batches). The
post title goes along only as a naming hint (Facebook titles are often just "Video by <author>"),
so Claude still writes the recipe name. The link is saved as the recipe's `orgURL` (its source
link in Mealie).

Video imports run as background jobs: `/transcribe` and `/transcribe-url` return `202 { jobId }`,
and the UI polls `GET /mealie/api/jobs/{id}` every 3 s (`running` → `done` with `recipe`, or
`error`). This keeps a long video from timing out in the browser. Finished jobs are kept for an
hour. Recipe generation itself waits up to `mealie.anthropic-timeout-seconds` (default 300).

```properties
# Absolute paths: the launchd daemon's PATH does not include /opt/homebrew/bin
mealie.yt-dlp-path=/opt/homebrew/bin/yt-dlp
mealie.yt-dlp-timeout-seconds=300
mealie.ffmpeg-path=/opt/homebrew/bin/ffmpeg
mealie.vision-url=http://localhost:8080/v1/chat/completions
mealie.vision-model=vision
mealie.max-frames=60
mealie.frames-per-batch=10
```

Only public posts work; private or friends-only Facebook posts fail with yt-dlp's login error.
Keep yt-dlp current (`brew upgrade yt-dlp`), since site changes break older versions.

When `mealie.enabled=false` (the default), no beans are created, no routes are registered,
and the `mealie.*` properties are never bound — the feature is completely dormant.

### Getting a Mealie API token

In your Mealie instance: **User menu → Manage Your Profile → API Tokens → Generate**.
Use a long-lived token and paste it into `mealie.token`.

---

## Endpoints

All endpoints are only active when `mealie.enabled=true`.

| Method | Path | Description |
|---|---|---|
| `GET` | `/mealie` | Serves the React UI (`index.html`) |
| `GET` | `/mealie/` | Same as above |
| `GET` | `/mealie/assets/**` | Static JS/CSS assets (served by Spring Boot resource handler) |
| `POST` | `/mealie/api/generate` | Generate a recipe via Claude; returns recipe JSON for review |
| `POST` | `/mealie/api/import-url` | Tell Mealie to scrape a recipe from a URL; returns `{ slug }` |
| `POST` | `/mealie/api/transcribe` | Upload a video/audio file; starts a job where Whisper transcribes it and Claude drafts a recipe for review |
| `POST` | `/mealie/api/transcribe-url` | `{ "url": ... }` — download a video post (Facebook, Instagram, TikTok, YouTube) with `yt-dlp`, transcribe it, and draft a recipe from the transcript plus the post caption (as a job) |
| `GET` | `/mealie/api/jobs/{id}` | Poll a transcribe job: `running`, `done` (with `recipe`), or `error` |
| `POST` | `/mealie/api/save` | Save a (possibly edited) recipe JSON to Mealie; returns `{ slug }` |

### `POST /mealie/api/generate`

```json
// Request
{ "prompt": "A spicy Thai basil chicken with jasmine rice, serves 4" }

// Response — Mealie-compatible recipe JSON
{
  "name": "Thai Basil Chicken",
  "description": "...",
  "recipeYield": "4 servings",
  "totalTime": "PT30M",
  "recipeIngredient": ["..."],
  "recipeInstructions": [{ "id": "1", "type": "HowToStep", "text": "..." }],
  ...
}
```

### `POST /mealie/api/import-url`

```json
// Request
{ "url": "https://www.seriouseats.com/some-great-recipe" }

// Response
{ "slug": "some-great-recipe" }
```

### `POST /mealie/api/save`

Body is the raw recipe JSON object (as returned by `/generate`, optionally edited).

```json
// Response
{ "slug": "thai-basil-chicken" }
```

The save flow is a two-step Mealie operation: `POST /api/recipes` (creates a stub, returns
the slug) followed by `PATCH /api/recipes/{slug}` (patches in the full recipe data).

Saving never replaces an existing recipe. If the name is taken, the new one is saved as
"Name (2)", "Name (3)", and so on, and the response is `{ "slug", "name" }` with the name actually
used. (Earlier versions deleted every recipe with the same name first.)

### Errors

Every failing endpoint returns `{ "error": <plain sentence>, "detail": <technical message> }`
(`FriendlyErrors`). The page shows `error`; `detail` is behind a "Details" toggle and in the log.

---

## Frontend

> **The live UI is the hand-written `src/main/resources/static/mealie/index.html`** (plain HTML +
> JS, mobile-first). The React source under `src/main/frontend/mealie/` is an older version
> without the video, review-form or resume features. **Don't run `mealieBuildFrontend`**: it
> would overwrite the live page with that older build.

The page is built for a non-technical user on a phone: a video link is the default tab, the
review step is an editable form (name, description, servings, ingredient rows, steps, tips), and
an **Advanced** toggle at the bottom opens the raw JSON (kept in sync with the form both ways).
A running video job and an unsaved draft are kept in `localStorage`, so locking the phone or
reloading the page carries on where it left off.

The React UI (`src/main/frontend/mealie/`) is a single-page app with two modes:

- **Generate with AI** — type a natural language prompt, Claude generates the recipe, you
  review (or edit the raw JSON), then save to Mealie
- **Import from URL** — paste a recipe URL; Mealie scrapes it server-side and imports it
  directly (no review step)

The UI is dark-themed and uses inline React styles (no external CSS framework).

### Source layout

```
src/main/frontend/mealie/
├── package.json          React 19 + Vite 6
├── vite.config.js        base=/mealie/, outDir → static/mealie/
└── src/
    ├── main.jsx
    ├── index.css
    └── App.jsx           All UI logic (~250 lines, inline styles)
```

---

## Development

### Gradle tasks

| Task | Description |
|---|---|
| `./gradlew mealieInstall` | `npm install` (runs automatically as a dependency) |
| `./gradlew mealieDevFrontend` | Start Vite dev server on port 5173 (hot reload) |
| `./gradlew mealieBuildFrontend` | Production build → `src/main/resources/static/mealie/` |
| `./gradlew mealieDev` | Start Spring Boot + Vite together (Ctrl-C kills both) |

### Two-terminal dev (hot reload)

```bash
# Terminal 1 — Spring Boot backend (mealie.enabled=true in mealie.properties)
./gradlew bootRun

# Terminal 2 — Vite dev server with hot reload
./gradlew mealieDevFrontend

# Open http://localhost:5173/mealie/
```

The Vite dev server proxies `/mealie/api/**` to `http://localhost:8080`, so both servers
need to be running.

### One-terminal dev

```bash
./gradlew mealieDev
# Open http://localhost:5173/mealie/   (hot reload via Vite)
# Open http://localhost:8080/mealie/   (served from Spring Boot static)
```

`mealieDev` starts npm in a background thread, then runs Spring Boot via `project.javaexec`
in the foreground. A JVM shutdown hook destroys the npm process when you Ctrl-C.

### Production build

```bash
# 1. Build the frontend into the Spring Boot static resource tree
./gradlew mealieBuildFrontend

# 2. Build and deploy the JAR (frontend is bundled inside)
./gradlew bootJar
scp build/libs/ai-router-*.jar run.sh brian@defiant.blantz.net:~/
ssh brian@defiant.blantz.net './run.sh'

# Open http://defiant.blantz.net:8080/mealie/
```

The built frontend files land in `src/main/resources/static/mealie/` and are included in
the Spring Boot fat JAR automatically. The `mealie/` static output directory is
`.gitignore`d (regenerated by `mealieBuildFrontend`); `node_modules/` is also ignored.

---

## Enabling in production

Edit `src/main/resources/mealie.properties` before building:

```properties
mealie.enabled=true
```

Or override at runtime without rebuilding:

```bash
./run.sh --mealie.enabled=true
```

The Anthropic API key must be present in the environment (or set directly in the property):

```bash
export ANTHROPIC_API_KEY=sk-ant-...
./run.sh --mealie.enabled=true
```
