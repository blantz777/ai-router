# Scheduled jobs and the morning briefing

Reference for the router, moved out of `CLAUDE.md` (Ai-router#46). A section named in quotes
that isn't in this file is found through the table "Reference by topic" in `CLAUDE.md`.

## Scheduled jobs (cluster-build#9)

Package `net.blantz.airouter.jobs`, settings `cluster.jobs.*` in `jobs.properties`. The jobs are
data: `~/ai-env/router/jobs.yaml` (`cluster.jobs.file`; the bundled `resources/jobs/jobs.yaml`,
whose header documents every key, is copied there when it is missing). `JobScheduler` reads it at
startup and on `POST /api/jobs/reload`, and runs each enabled job on its Spring cron on its own
two-thread scheduler (`JobsConfig`; not a bean, so Boot's `@Scheduled` scheduler is untouched).

- **Kinds:** `briefing` (the morning briefing below) and `prompt`: its `inputs` are fetched first
  (`http` a plain GET, e.g. a service's `/api/version` on this network, so not behind the URL
  guard: the owner writes its URL in `jobs.yaml`, no model does; `fetch` through
  `fetch_page`; `search` through `web_search`), each fitted into its limit (below) and fenced as
  data, then the prompt goes to `brainiac` or `fast` (`jobStrongModel` / `jobFastModel` in `ModelBeans`:
  the role's first backend at `background` priority in the node gates). The model may call only
  the `tools` the job names, and only tools that need no confirmation (`PromptJobRunner.check`;
  a job has no one to confirm, so its untrusted inputs never meet a write tool). The model may
  call tools `cluster.jobs.max-tool-rounds` (12) times in a row, and its part of a run may take
  `cluster.jobs.run-timeout` (30 minutes); past either the run fails, and the model's thread is
  interrupted (Ai-router#43). `${...}` in the file is resolved from the router's settings.
- **Input limits** (Ai-router#57): an input gets 12,000 characters
  (`PromptJobRunner.MAX_INPUT_CHARS`) unless it names its own beside it (`limit: 30000`, from
  1,000 to 60,000; the limits of a job's inputs together must still fit its model's context,
  which nothing checks). An input within its limit is passed as fetched. A longer one is fitted
  by `InputTrim`: JSON first loses the fields a reader has no use for (`assets`, `reactions`,
  `node_id`, `performed_via_github_app`, every `url` and `*_url`, nulls; an account object
  becomes its `login`), and when that is not enough its long texts are each shortened to the
  same length, the longest that fits (never under 200), marked ` … [cut N characters]`, so each
  release of a list keeps its tag, its date and an equal share of its notes. Anything else (a
  feed, a page's text, JSON that still doesn't fit) is cut at the limit and ends in `[cut]`. A
  `fetch` input reads the page up to the input's limit, not `fetch-page.max-chars`. A run
  records the inputs that lost content (`cutInputs`, one line each; dropping the noise fields
  alone doesn't count) and logs them at WARN, so a job reading half an input shows in `GET
  /api/jobs/{name}/runs`. Before this a release list was cut after its first release's assets.
- **Tied to an issue** (`issue: owner/repo#n`): each run first reads the issue's state from
  Forgejo (`IssueClient`, `cluster.jobs.forgejo-url`, git-agent's token file, so comments appear
  as git-agent). Closed: the job is **retired**, cut from `jobs.yaml` as text (its comments with
  it, every other line kept) into `jobs-retired.yaml` with the date and reason, and unscheduled, so
  a closed issue is never checked again. Unreachable: the run is `SKIPPED`. Open: after the run
  the job comments its answer (`comment: change`, the default, only when its `RESULT:` line
  differs from the last comment's; `always`; `never`) and a `RESULT` equal to `attention` adds
  `needs-you`. A job never closes its issue.
- **Runs:** one JSON line each in `cluster.jobs.dir/<job>.jsonl` (newest `keep`, 50): outcome
  (`OK`, `FAILED`, `SKIPPED`, `RETIRED`), the `RESULT:` value (else the first line), the answer,
  whether it commented, the inputs that were cut. `jobs-state.json` there holds each job's last run and last commented
  result. `catch-up: true` runs a job once at startup when its time passed while the router was
  down (the briefing has it).
- **API and page:** `GET /api/jobs` (jobs, next and last run, the file's problems), `GET
  /api/jobs/{name}/runs`, `POST /api/jobs/{name}/run` and `POST /api/jobs/reload` (the router's
  own host only, `config/ThisHost`); the dashboard's "Scheduled Jobs" table, with "Run now".
- **Jobs today:** `briefing` (08:00) and `ollama-image-check` (Mondays 09:00, Ai-router#4: the two
  Ollamas' versions and Ollama's release notes; comments on #4 when the answer changes).
- YAML reads `off`, `no`, `yes` and `on` as booleans: quote such a name or value (`attention:
  "yes"`).

### The morning briefing (cluster-build#11)

Settings `cluster.briefing.*` in `jobs.properties`. The start of cluster-build#10's outbound
channel (email).

- **When:** the `briefing` job in `jobs.yaml` (08:00 America/New_York, after the daily feed
  fetches on mini3; `cluster.briefing.zone` is only the zone of the dates it shows).
  `POST /api/jobs/briefing/run?send=false|true` builds one outside the schedule, from the
  router's own host only; `GET /api/jobs/briefing/latest` shows the newest briefing.
- **What it reads** (`FeedItems`): the first chunk of every RSS item in `documents` published
  since the last briefing *sent* (`out-dir/briefing-last-sent.txt`; `first-lookback` 24 h
  before the first, never more than `max-lookback` 3 days), from ingest-watcher's per-item
  documents (`published_at`, `link`, Apple's `summary`).
- **Sorting** (`TopicClassifier`): `classify-model`, gpt-oss:120b on brainiac, at `background`
  in its gate, 40 items per call: lettered topics, numbered items, one `number: letter` line back
  (`-` for none), parsed strictly. Measured 2026-11-22 on 47 items: the 4B fast model put UK
  politics under US politics and made Science a catch-all; gpt-oss sorted them correctly, in 28 s.
  An item the model leaves unsorted (failure, omission) joins the topic of its closest
  description phrase at `fallback-min-score` (0.4, all-MiniLM on title and summary).
- **Stories** (`BriefingSelector`, no model): per topic, the same story from several sources is
  folded into one (title-and-summary embedding ≥ `same-story` 0.75, the same link or title), more
  sources first, then newest, at most `per-topic` 6.
- **Overview and more reading:** per topic, gpt-oss (`overview-with-classifier`; else the fast
  model) writes 2–3 sentences from the stories' titles and summaries, the items fenced as data
  (`BackgroundChat`, also used by the conversation summaries). `MoreReading` asks SearXNG for the
  lead story's title and keeps the first result from a site the topic's links aren't on, by name
  (`bbc.com` = `bbc.co.uk`).
- **The email** (`BriefingRenderer`): HTML with inline styles and a text part. Every title,
  summary and link comes from the feed items, escaped; only `http(s)` links. No model holds a
  tool or chooses an address.
- **Mail** (`Mailer`, Spring's `JavaMailSenderImpl`): settings read on each send from
  `mail-settings` (`~/ai-env/router/smtp.properties`: `host`, `port`, `username`,
  `password-file` (here `~/.config/mailer/email-token`, the iCloud app-specific password Forgejo's
  mailer uses) or `password`, `from`, `to`, `starttls`). Without the file the briefing is only
  saved. Only a briefing actually sent moves the "since" mark; nothing new sends nothing.
- **Saved:** each briefing as `out-dir/briefing-<time>.html` (`~/ai-env/router/jobs`, newest
  `keep` 14).
- **Live check without the router:** `BriefingLiveTest` builds one from the real Qdrant, models
  and SearXNG when `BRIEFING_LIVE_DIR` is set (mails it with `BRIEFING_LIVE_SEND=1`); run it with
  `./gradlew :ai-router:test --rerun --tests '*BriefingLiveTest'`.
