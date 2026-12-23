# Intel Mac Mini #1 — Implementation Plan

> **Archived 2026-11-10 — implemented.** ingest-watcher, Prometheus/Grafana and SearXNG all run; ingest-watcher lives on mini3 (the 2018 Intel Mini), not mini1. See each repo's CLAUDE.md for the current setup.
**10.0.1.252 | June 2026**

---

## Table of Contents

1. [Document Ingestion Pipeline](#section-1-document-ingestion-pipeline)
2. [Prometheus + Grafana Monitoring](#section-2-prometheus--grafana-monitoring)
3. [SearXNG Self-Hosted Search Engine](#section-3-searxng-self-hosted-search-engine)

---

# Section 1: Document Ingestion Pipeline

## 1.1 Overview

Intel Mini #1 (10.0.1.252) runs an automated two-stage RAG ingestion pipeline that keeps the cluster knowledge base current without manual steps:

- **Fetch Layer** — cron jobs pull content from websites, RSS feeds, and remote directories into `~/ingest/staging/` on a per-source schedule
- **Ingestion Watcher** — a Spring Boot service watches the staging area, parses every new or changed file, chunks, embeds with AllMiniLmL6V2, and upserts to Qdrant

The Qdrant `documents` collection (384-dim cosine) at `10.0.0.254:6334` is already operational. FastAgent and PlannerAgent query it at inference time — no router code changes are needed to benefit from ingested content.

## 1.2 Architecture

```
  +------------------------------------------------------------------+
  |               Intel Mini #1  (10.0.1.252)                       |
  |                                                                  |
  |  +--- Cron Scheduler ---------------------------------------+    |
  |  | HTTrack (weekly)  rclone (weekly)  RSS scripts (4h/daily)|    |
  |  | wget (daily)      IMDB download (monthly)                |    |
  |  +--------------------------|------------------------------+    |
  |                             | writes files                      |
  |                             v                                    |
  |                  ~/ingest/staging/                               |
  |              (reuters/  spring-docs/  memory-alpha/  ...)        |
  |                             | WatchService detects changes       |
  |                             v                                    |
  |  +--- Ingestion Watcher (Spring Boot) --------------------+    |
  |  | FileWatcher -> ChangeDetector (.sha256 sidecar)         |    |
  |  | DocumentParser (Apache Tika: HTML, PDF, DOCX, TSV)      |    |
  |  | Chunker  (512 tokens / 64 overlap)                      |    |
  |  | Embedder (AllMiniLmL6V2 -- 384 dim)                     |    |
  |  | Qdrant Upsert (gRPC :6334)                              |    |
  |  +--------------------------|-----------------------------+    |
  +------------------------------|------------------------------------+
                                 | upsert chunks + embeddings
                                 v
                  +--------------------------+
                  | Qdrant NAS               |
                  | 10.0.0.254:6334          |
                  | collection: documents    |
                  +-----------|---------------+
                              | RAG retrieval at inference time
                              v
                  +--------------------------+
                  | Ai-Router                |
                  | 10.0.1.251:8080          |
                  | FastAgent / PlannerAgent |
                  +--------------------------+
```
*Figure 1 — Document Ingestion Pipeline*

## 1.3 Setup Steps

### Intel Mini #1 (10.0.1.252)

1. Create directory tree:
   ```bash
   mkdir -p ~/ingest/staging ~/ingest/scripts ~/ingest/logs
   ```

2. Install fetch tools:
   ```bash
   sudo apt update && sudo apt install -y httrack wget libxml2-utils
   curl https://rclone.org/install.sh | sudo bash
   ```

3. Copy fetch scripts to `~/ingest/scripts/` (see Section 1.4) and make executable:
   ```bash
   chmod +x ~/ingest/scripts/*.sh
   ```

4. Run initial fetches manually to validate output before enabling cron.

5. Build the Ingestion Watcher JAR on your dev machine (see Section 1.6), then deploy:
   ```bash
   scp ingest-watcher-*.jar run.sh brian@10.0.1.252:~/
   ```

6. Start the watcher:
   ```bash
   ssh brian@10.0.1.252 './run.sh'
   ```

7. Add crontab entries (see Section 1.5):
   ```bash
   crontab -e
   ```

8. Monitor Qdrant collection size to confirm ingestion is working:
   ```bash
   curl http://10.0.0.254:6333/collections/documents
   ```

### Other Machines — No Action Required

- **Qdrant (10.0.0.254):** already running, no changes needed
- **Ai-Router (10.0.1.251):** already queries Qdrant; tune retriever settings in `application.properties` after volumes grow

## 1.4 Fetch Scripts

### fetch-rss.sh

```bash
#!/bin/bash
# Usage: fetch-rss.sh <feed-url> <output-dir>
# Saves the raw RSS/Atom XML; Apache Tika in the Ingestion Watcher extracts the text.
# Fixed filename so the ChangeDetector .sha256 sidecar suppresses re-ingestion of unchanged feeds.
FEED=$1
OUTDIR=$2
SOURCE=$(basename "$OUTDIR")
mkdir -p "$OUTDIR" ~/ingest/status
curl -sL "$FEED" > "$OUTDIR/feed.xml"
date -u +"%Y-%m-%dT%H:%M:%SZ" > ~/ingest/status/${SOURCE}.last_run
```

### fetch-imdb.sh

> **Note:** Do NOT crawl imdb.com — they block scrapers. Use the free public datasets at datasets.imdbws.com only.

```bash
#!/bin/bash
OUTDIR=~/ingest/staging/imdb
mkdir -p "$OUTDIR" ~/ingest/status
for file in title.basics title.ratings title.principals; do
  curl -L "https://datasets.imdbws.com/${file}.tsv.gz" | gunzip > "$OUTDIR/${file}.tsv"
done
date -u +"%Y-%m-%dT%H:%M:%SZ" > ~/ingest/status/imdb.last_run
```

### fetch-httrack.sh

```bash
#!/bin/bash
# Usage: fetch-httrack.sh <source-name> <httrack args...>
# Runs httrack then writes a timestamp to ~/ingest/status/<source>.last_run
SOURCE=$1
shift
mkdir -p ~/ingest/status
httrack "$@"
date -u +"%Y-%m-%dT%H:%M:%SZ" > ~/ingest/status/${SOURCE}.last_run
```

### HTTrack Examples

> **Note:** For fandom wikis, exclude `Special:`, `User:`, `Talk:`, `File:`, `Template:` namespaces to avoid non-content pages.

```bash
# Spring Boot docs
httrack "https://docs.spring.io/spring-boot/docs/current/reference/html/" \
  -O ~/ingest/staging/spring-docs -r2 +*.html -*.css -*.js --mirror --robots=0

# Memory Alpha -- scoped to /wiki/ namespace only
httrack "https://memory-alpha.fandom.com/wiki/Main_Page" \
  -O ~/ingest/staging/memory-alpha -r3 \
  "+memory-alpha.fandom.com/wiki/*" \
  "-memory-alpha.fandom.com/wiki/Special:*" \
  "-memory-alpha.fandom.com/wiki/User:*" \
  "-memory-alpha.fandom.com/wiki/Talk:*" --mirror
```

## 1.5 Cron Schedule (`crontab -e` on Mini #1)

```cron
# News RSS -- every 4 hours
0 */4 * * *  ~/ingest/scripts/fetch-rss.sh https://feeds.npr.org/1001/rss.xml ~/ingest/staging/npr
0 */4 * * *  ~/ingest/scripts/fetch-rss.sh https://feeds.bbci.co.uk/news/rss.xml ~/ingest/staging/bbc
0 */4 * * *  ~/ingest/scripts/fetch-rss.sh https://feeds.arstechnica.com/arstechnica/index ~/ingest/staging/arstechnica

# Apple/Mac RSS -- daily 5am
0 5 * * *  ~/ingest/scripts/fetch-rss.sh https://feeds.macrumors.com/MacRumors-Front ~/ingest/staging/macrumors
0 5 * * *  ~/ingest/scripts/fetch-rss.sh https://9to5mac.com/feed/ ~/ingest/staging/9to5mac
0 5 * * *  ~/ingest/scripts/fetch-rss.sh https://appleinsider.com/rss/news/ ~/ingest/staging/appleinsider

# Entertainment RSS -- daily 6am
0 6 * * *  ~/ingest/scripts/fetch-rss.sh https://deadline.com/feed/ ~/ingest/staging/deadline
0 6 * * *  ~/ingest/scripts/fetch-rss.sh https://www.hollywoodreporter.com/feed/ ~/ingest/staging/thr

# Site mirrors -- weekly Sunday 2am
0 2 * * 0  ~/ingest/scripts/fetch-httrack.sh spring-docs "https://docs.spring.io/spring-boot/docs/current/reference/html/" -O ~/ingest/staging/spring-docs -r2 +*.html --mirror --robots=0
0 2 * * 0  ~/ingest/scripts/fetch-httrack.sh langchain4j-docs "https://docs.langchain4j.dev/" -O ~/ingest/staging/langchain4j-docs -r3 +*.html --mirror
0 2 * * 0  ~/ingest/scripts/fetch-httrack.sh baeldung "https://www.baeldung.com/" -O ~/ingest/staging/baeldung -r2 +*.html --mirror --robots=0

# Fandom wikis -- monthly 1st 3am
0 3 1 * *  ~/ingest/scripts/fetch-httrack.sh memory-alpha "https://memory-alpha.fandom.com/wiki/Main_Page" -O ~/ingest/staging/memory-alpha -r3 "+memory-alpha.fandom.com/wiki/*" "-memory-alpha.fandom.com/wiki/Special:*" "-memory-alpha.fandom.com/wiki/User:*" "-memory-alpha.fandom.com/wiki/Talk:*" --mirror
0 3 1 * *  ~/ingest/scripts/fetch-httrack.sh wookieepedia "https://starwars.fandom.com/wiki/Main_Page" -O ~/ingest/staging/wookieepedia -r3 "+starwars.fandom.com/wiki/*" "-starwars.fandom.com/wiki/Special:*" --mirror

# IMDB datasets -- monthly 1st 4am
0 4 1 * *  ~/ingest/scripts/fetch-imdb.sh
```

## 1.6 Source Catalog

| Category | Source | URL | Method | Schedule | Format |
|---|---|---|---|---|---|
| Java/Dev | Java 21 API Docs | docs.oracle.com/.../api/ | HTTrack -r2 | Weekly | HTML |
| Java/Dev | Spring Boot Docs | docs.spring.io/spring-boot/... | HTTrack -r2 | Weekly | HTML |
| Java/Dev | Baeldung | baeldung.com | HTTrack -r2 | Weekly | HTML |
| Java/Dev | LangChain4j Docs | docs.langchain4j.dev | HTTrack -r3 | Weekly | HTML |
| Java/Dev | Ollama Docs | ollama.com/docs | wget recursive | Weekly | HTML |
| Apple/Mac | MacRumors | feeds.macrumors.com/MacRumors-Front | RSS | Daily | XML |
| Apple/Mac | Macworld | macworld.com | RSS | Daily | XML→TXT |
| Apple/Mac | 9to5Mac | 9to5mac.com | RSS | Daily | XML→TXT |
| Apple/Mac | AppleInsider | appleinsider.com | RSS | Daily | XML→TXT |
| Apple/Mac | Apple Dev Docs | developer.apple.com/documentation/ | HTTrack scoped | Weekly | HTML |
| Sci-Fi | Memory Alpha | memory-alpha.fandom.com/wiki/ | HTTrack scoped | Monthly | HTML |
| Sci-Fi | Wookieepedia | starwars.fandom.com/wiki/ | HTTrack scoped | Monthly | HTML |
| Sci-Fi | Tor.com | tor.com | HTTrack -r2 | Weekly | HTML |
| Sci-Fi | Sci-Fi Stack Exch. | scifi.stackexchange.com | Data dump | Monthly | XML |
| News | NPR News | feeds.npr.org/1001/rss.xml | RSS | Every 4h | XML |
| News | AP News | apnews.com | wget scoped | Daily | HTML |
| News | Ars Technica | feeds.arstechnica.com/... | RSS | Daily | XML→TXT |
| News | BBC News | feeds.bbci.co.uk/news/rss.xml | RSS | Daily | XML→TXT |
| Entertainment | Variety | variety.com | HTTrack -r1 | Daily | HTML |
| Entertainment | IMDB | datasets.imdbws.com | Direct download | Monthly | TSV |
| Entertainment | Hollywood Reporter | hollywoodreporter.com | RSS | Daily | XML→TXT |
| Entertainment | Deadline | deadline.com | RSS | Daily | XML→TXT |

> **Note:** IMDB: use datasets.imdbws.com only. Fandom wikis: scope to /wiki/ namespace, exclude Special:, User:, Talk:, File:, Template: pages.

## 1.7 Ingestion Watcher — Spring Boot Project

This is a **new, separate Spring Boot project** — not part of Ai-Router. Create it at `~/git/ai/ingest-watcher/`.

### Project Structure

```
ingest-watcher/
+-- build.gradle
+-- settings.gradle
+-- run.sh
+-- src/main/java/net/blantz/ingest/
|   +-- IngestWatcherApplication.java
|   +-- watcher/
|   |   +-- StagingDirectoryWatcher.java
|   +-- service/
|   |   +-- IngestionService.java
|   +-- parser/
|   |   +-- DocumentParser.java
|   +-- hash/
|       +-- ChangeDetector.java
+-- src/main/resources/
    +-- application.properties
```

### build.gradle

```groovy
plugins {
    id 'org.springframework.boot' version '3.5.3'
    id 'io.spring.dependency-management' version '1.1.7'
    id 'java'
}
group = 'net.blantz'
version = '0.0.1-SNAPSHOT'
java.sourceCompatibility = JavaVersion.VERSION_21
repositories { mavenCentral() }
dependencyManagement {
    imports {
        mavenBom "dev.langchain4j:langchain4j-bom:1.0.0-beta1"
    }
}
dependencies {
    implementation 'org.springframework.boot:spring-boot-starter'
    implementation 'dev.langchain4j:langchain4j'
    implementation 'dev.langchain4j:langchain4j-embeddings-all-minilm-l6-v2'
    implementation 'dev.langchain4j:langchain4j-qdrant'
    implementation 'org.apache.tika:tika-core:2.9.2'
    implementation 'org.apache.tika:tika-parsers-standard-package:2.9.2'
    implementation 'com.rometools:rome:2.1.0'
}
```

### application.properties

```properties
ingest.staging-dir=${user.home}/ingest/staging
qdrant.host=10.0.0.254
qdrant.port=6334
qdrant.collection=documents
logging.level.net.blantz=INFO
```

### run.sh

```bash
#!/bin/bash
exec java --enable-native-access=ALL-UNNAMED -jar ingest-watcher-*.jar "$@"
```

### StagingDirectoryWatcher.java

```java
@Component
public class StagingDirectoryWatcher {
    private final IngestionService ingestionService;

    public StagingDirectoryWatcher(IngestionService ingestionService) {
        this.ingestionService = ingestionService;
    }

    @PostConstruct
    public void start() throws IOException {
        WatchService watcher = FileSystems.getDefault().newWatchService();
        Path staging = Path.of(System.getProperty("user.home"), "ingest", "staging");
        Files.walk(staging).filter(Files::isDirectory).forEach(p -> {
            try { p.register(watcher, ENTRY_CREATE, ENTRY_MODIFY); }
            catch (IOException e) { log.warn("Cannot watch {}: {}", p, e.getMessage()); }
        });
        Thread.ofVirtual().name("ingest-watcher").start(() -> pollLoop(watcher));
        log.info("StagingDirectoryWatcher: watching {}", staging);
    }

    private void pollLoop(WatchService watcher) {
        while (true) {
            WatchKey key = watcher.take();
            for (WatchEvent<?> event : key.pollEvents()) {
                Path changed = ((Path) key.watchable()).resolve((Path) event.context());
                if (Files.isRegularFile(changed) && !changed.toString().endsWith(".sha256"))
                    ingestionService.ingest(changed);
            }
            key.reset();
        }
    }
}
```

### IngestionService.java

```java
@Service
public class IngestionService {
    private final DocumentParser parser;
    private final ChangeDetector changeDetector;
    private final EmbeddingModel embeddingModel;
    private final EmbeddingStore<TextSegment> store;
    private final DocumentSplitter splitter;

    public IngestionService(DocumentParser parser, ChangeDetector changeDetector,
                            @Value("${qdrant.host}") String host,
                            @Value("${qdrant.port}") int port,
                            @Value("${qdrant.collection}") String collection) {
        this.parser = parser;
        this.changeDetector = changeDetector;
        this.embeddingModel = new AllMiniLmL6V2EmbeddingModel();
        this.store = QdrantEmbeddingStore.builder()
            .host(host).port(port).collectionName(collection).build();
        this.splitter = DocumentSplitters.recursive(512, 64, new OpenAiTokenizer());
    }

    public void ingest(Path file) {
        if (!changeDetector.hasChanged(file)) return;
        String text = parser.parse(file);
        if (text.isBlank()) return;
        String source = file.getParent().getFileName().toString();
        List<TextSegment> segments = splitter.split(Document.from(text)).stream()
            .map(seg -> TextSegment.from(seg.text(),
                new Metadata().put("source", source)
                              .put("file", file.getFileName().toString())
                              .put("ingested_at", Instant.now().toString())))
            .toList();
        List<Embedding> embeddings = embeddingModel.embedAll(segments).content();
        store.addAll(embeddings, segments);
        log.info("Ingested {} segments from {}", segments.size(), file);
    }
}
```

### DocumentParser.java

```java
@Component
public class DocumentParser {
    public String parse(Path file) {
        AutoDetectParser parser = new AutoDetectParser();
        BodyContentHandler handler = new BodyContentHandler(-1);
        Metadata metadata = new Metadata();
        try (InputStream stream = Files.newInputStream(file)) {
            parser.parse(stream, handler, metadata);
            return handler.toString().strip();
        } catch (Exception e) {
            log.warn("DocumentParser: failed to parse {} -- {}", file, e.getMessage());
            return "";
        }
    }
}
```

### ChangeDetector.java

```java
@Component
public class ChangeDetector {
    public boolean hasChanged(Path file) {
        Path sidecar = file.resolveSibling(file.getFileName() + ".sha256");
        try {
            String current = sha256(file);
            if (Files.exists(sidecar) && Files.readString(sidecar).strip().equals(current))
                return false;
            Files.writeString(sidecar, current);
            return true;
        } catch (IOException e) { return true; }
    }

    private String sha256(Path file) throws IOException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update(Files.readAllBytes(file));
        return HexFormat.of().formatHex(digest.digest());
    }
}
```

## 1.8 Qdrant Collection Strategy

### Option A — Single Collection (Recommended to Start)

Use the existing `documents` collection. Filter by the `source` metadata field at query time. No router code changes required.

### Option B — Per-Category Collections

Separate collections: `docs-dev`, `docs-scifi`, `docs-news`, `docs-mac`, `docs-entertainment`. More retrieval control; requires router changes. Migrate here if relevance degrades with volume.

### Retriever Tuning in application.properties (Ai-Router)

```properties
retriever.rag.max-results=8       # increase if answers feel incomplete
retriever.rag.min-score=0.65      # lower if too many queries return nothing
retriever.planner.max-results=5
retriever.planner.min-score=0.72
```

## TODO — Deferred Items

- Rome RSS library in the watcher for richer article body extraction (shell scripts only capture raw description field)
- Incremental fandom wiki sync using MediaWiki API (`action=query&list=recentchanges`) to avoid full monthly re-crawl
- Custom IMDB TSV parser joining `title.basics` + `title.principals` into per-title documents before chunking
- Dead-link detector: check crawled URLs still return 200; prune stale Qdrant segments by metadata `url` field
- Per-category Qdrant collections (Option B) if single-collection retrieval degrades with volume
- rclone configuration for cloud/SFTP/SMB remote sources

---

# Section 2: Prometheus + Grafana Monitoring

## 2.1 Overview

Intel Mini #1 (10.0.1.252) runs Prometheus — a time-series metrics database that scrapes the Ai-Router every 15 seconds. Your existing Grafana instance connects to Prometheus as a data source and visualises the data in dashboards.

This section assumes you have Grafana running and can log in, but have not used it extensively. Every step is described in full.

## 2.2 Architecture

```
  +------------------------------------------------------------------+
  |  Ai-Router  (10.0.1.251:8080)                                   |
  |  Spring Boot Actuator                                           |
  |  GET /actuator/prometheus  ->  Micrometer metrics (text/plain)  |
  +------------------------------------------------------------------+
                              |
  +------------------------------------------------------------------+
  |  Node Exporter (optional)  (10.0.1.251:9100)                    |
  |  Host CPU, memory, disk I/O, network stats                      |
  +------------------------------------------------------------------+
                              |  scrape every 15 s
                              v
  +------------------------------------------------------------------+
  |  Intel Mini #1  (10.0.1.252)                                    |
  |                                                                  |
  |  +--- Prometheus :9090 -----------------------------------+     |
  |  |  prometheus.yml -> scrape_configs (ai-router, node)    |     |
  |  |  TSDB storage: /prometheus  (30-day retention)         |     |
  |  +--------------------------------------------------------+     |
  +------------------------------------------------------------------+
                              |  PromQL queries
                              v
  +------------------------------------------------------------------+
  |  Grafana  (your existing instance)                              |
  |  Data source: Prometheus at http://10.0.1.252:9090             |
  |  Dashboards: JVM (4701)  /  Spring Boot (11378)                |
  |              Node Exporter (1860)  /  Custom MCP panels        |
  +------------------------------------------------------------------+
```
*Figure 2 — Prometheus + Grafana Metrics Pipeline*

## 2.3 Setup Steps

> **Status: Ai-Router side DONE.** `io.micrometer:micrometer-registry-prometheus` is already in
> `build.gradle` and the `management.*` properties (Steps 1–2 below) are already set in
> `application.properties` — `/actuator/prometheus` is exposed. The Prometheus + Grafana setup on
> Intel Mini #1 (and optional Node Exporter) is host-side work not tracked in this repo.

### Ai-Router (10.0.1.251) — Spring Boot Changes

#### Step 1: Add Micrometer Prometheus dependency

In `build.gradle`, add to the dependencies block:

```groovy
implementation 'io.micrometer:micrometer-registry-prometheus'
```

#### Step 2: Expose the Prometheus endpoint

In `application.properties`, append `,prometheus`:

```properties
management.endpoints.web.exposure.include=health,info,metrics,mappings,loggers,prometheus
management.endpoint.prometheus.enabled=true
management.metrics.export.prometheus.enabled=true
```

#### Step 3: Build and deploy, then verify

```bash
curl http://10.0.1.251:8080/actuator/prometheus
# Expected: hundreds of lines like:
#   # HELP jvm_memory_used_bytes ...
#   jvm_memory_used_bytes{area="heap",...} 1.23456789E8
#   http_server_requests_seconds_count{...} 42.0
```

#### Step 4 (Optional): Node Exporter for host-level metrics

Node Exporter is a small binary exposing CPU, memory, disk, and network stats from the host OS.

```bash
# macOS ARM64
curl -LO https://github.com/prometheus/node_exporter/releases/download/v1.8.1/node_exporter-1.8.1.darwin-arm64.tar.gz
tar xzf node_exporter-*.tar.gz
./node_exporter-*/node_exporter &   # add to launchd for persistence

# Verify
curl http://10.0.1.251:9100/metrics
```

### Intel Mini #1 (10.0.1.252) — Prometheus Setup

#### Step 1: Create config directory

```bash
sudo mkdir -p /opt/prometheus
```

#### Step 2: Create `/opt/prometheus/prometheus.yml`

```yaml
global:
  scrape_interval: 15s
  evaluation_interval: 15s

scrape_configs:
  - job_name: 'ai-router'
    metrics_path: '/actuator/prometheus'
    static_configs:
      - targets: ['10.0.1.251:8080']
        labels:
          instance: 'ai-router'

  # Remove this block if you skipped Node Exporter above
  - job_name: 'node-m4mini'
    static_configs:
      - targets: ['10.0.1.251:9100']
        labels:
          instance: 'm4-mini'
```

#### Step 3: Start Prometheus

```bash
cd /opt/prometheus && docker compose up -d
```

#### Step 4: Verify Prometheus is scraping

Open `http://10.0.1.252:9090` in your browser. Click **Status → Targets**. You should see `ai-router` with State = **UP**.

> **Note:** If State = DOWN: check that the Ai-Router is running and that Mini #1 can reach `10.0.1.251:8080`.

### Grafana — Connecting Prometheus (Step-by-Step)

All steps below are in the Grafana web UI. Log in to your existing Grafana instance.

#### Step 1: Add Prometheus as a data source

1. In the left sidebar, click the gear icon (Settings) → **Data Sources**
2. Click **Add data source**
3. Click **Prometheus** from the list
4. In the HTTP section, set **URL** to: `http://10.0.1.252:9090`
5. Leave everything else at defaults
6. Scroll down and click **Save & Test**
7. You should see a green checkmark: *Successfully queried the Prometheus API*

> **Note:** If you see a connection error: run `docker ps` on Mini #1 to confirm Prometheus is up, then check that your Grafana host can reach `10.0.1.252:9090`.

#### Step 2: Import the JVM dashboard (ID 4701)

Shows heap memory, GC pause time, thread count, and class loading from your Spring Boot app.

1. In the left sidebar, click **+ (Create) → Import**
2. In "Import via grafana.com", type `4701` and click **Load**
3. In the Prometheus dropdown, select the data source you just added
4. Click **Import**
5. Change the `instance` dropdown at the top to `ai-router`

#### Step 3: Import the Spring Boot dashboard (ID 11378)

Shows HTTP request rate, error rate, and response time percentiles (p50, p95, p99).

1. Click **+ → Import**, enter `11378`, click **Load**
2. Select your Prometheus data source and click **Import**
3. Look for panels "HTTP Request Rate" and "Response Time"

#### Step 4: Import the Node Exporter dashboard (ID 1860) — if Node Exporter is installed

1. Click **+ → Import**, enter `1860`, click **Load**
2. Select your Prometheus data source and click **Import**
3. Shows CPU usage, memory, disk I/O, and network for the M4 Mini host

#### Step 5: Create a custom MCP tool call panel

1. On any dashboard, click **Add → Visualization**
2. In the query field, enter this PromQL expression:
   ```
   rate(http_server_requests_seconds_count{uri=~"/mcp.*"}[5m])
   ```
3. Set visualization type to **Time series**, title it "MCP Tool Calls/sec", and save

## 2.4 Docker Compose — `/opt/prometheus/docker-compose.yml`

```yaml
version: '3.8'

services:
  prometheus:
    image: prom/prometheus:latest
    container_name: prometheus
    restart: unless-stopped
    ports:
      - "9090:9090"
    volumes:
      - ./prometheus.yml:/etc/prometheus/prometheus.yml:ro
      - prometheus_data:/prometheus
    command:
      - '--config.file=/etc/prometheus/prometheus.yml'
      - '--storage.tsdb.path=/prometheus'
      - '--storage.tsdb.retention.time=30d'
      - '--web.enable-lifecycle'

volumes:
  prometheus_data:
```

Common commands:

```bash
cd /opt/prometheus
docker compose up -d                          # start
docker compose logs -f                        # watch logs
docker compose down                           # stop
docker compose pull && docker compose up -d   # upgrade
```

## 2.5 Key Metrics Reference

| Metric | What It Shows | Alert If... |
|---|---|---|
| `jvm_memory_used_bytes{area="heap"}` | JVM heap usage | > 80% of configured max |
| `http_server_requests_seconds_count` | Total HTTP requests (rate) | Sudden drop to zero (service down) |
| `http_server_requests_seconds_sum / _count` | Average response time | > 30 s for tool call endpoints |
| `process_cpu_usage` | JVM process CPU % | > 90% sustained for > 5 min |
| `jvm_gc_pause_seconds_sum` | GC pause accumulated | > 5 s total in any 1-min window |
| `system_cpu_usage` | Host CPU % (Node Exporter) | > 95% sustained |

## TODO — Deferred Items

- Alertmanager on Mini #1 alongside Prometheus — routes threshold alerts to email, Slack, or webhook
- Loki + Promtail log aggregation — sends Spring Boot logs to Grafana for correlated metrics+logs view (full PLG stack)
- Custom Grafana dashboard panels for MCP tool call latency broken down by tool name
- Prometheus metrics in the Ingestion Watcher: ingestion rate per source, chunk count, embedding latency

---

# Section 3: SearXNG Self-Hosted Search Engine

> **Status: Ai-Router integration IMPLEMENTED.** `searxng.url` is set in `application.properties`,
> `WebSearchTool` exists in `net.blantz.airouter.tools`, and `web_search` is registered in
> `ClusterMcpTools`. Two deltas from the plan below: (1) the `isWebSearchRequest(...)` keyword
> predicate lives on **`WebSearchTool`** (a static method referenced from `ClusterMcpTools`), not on
> `ClusterMcpTools`; (2) it **deliberately does NOT match weather/forecast prompts** — those route
> to the dedicated `get_weather_forecast` MCP tool, which `web_search` would otherwise shadow.
> The "graceful search-unavailable" TODO item is also already done (`WebSearchTool.search()` returns
> a fallback message instead of throwing). The `tools/call` registration uses
> `ToolDefinition.of(name, description, List<ToolParameter>, predicate, executor)` — the
> `Map.of("query","string")` / trailing-boolean form in §3.3 is illustrative, not the current API.

## 3.1 Overview

SearXNG is an open-source metasearch engine that aggregates results from Google, Bing, DuckDuckGo, Wikipedia, Stack Overflow, and dozens of other sources. It runs on Intel Mini #1, requires no API keys, and has no per-query rate limits.

Once deployed, it is integrated into the Ai-Router as a `web_search` MCP tool. Claude Code (or any MCP client) can call it to get real-time web results for topics outside the model training data or knowledge cutoff.

> **Note:** The original design document assigned SearXNG to Mini #2 (10.0.1.253). Since both roles are now consolidated on Mini #1 (10.0.1.252), SearXNG runs here alongside Prometheus.

## 3.2 Architecture

```
  User query
      |
      v
  +-----------------------------------------------------+
  |  Ai-Router  (10.0.1.251:8080)                       |
  |  MCP tool: web_search                               |
  |  WebSearchTool.java                                 |
  +-----------------------------------------------------+
      |  GET /search?q=...&format=json
      v
  +-----------------------------------------------------+
  |  SearXNG  (10.0.1.252:8888)                         |
  |  settings.yml: google, bing, ddg, wikipedia, so     |
  +-------+----------+----------+----------+------------+
          |          |          |          |
          v          v          v          v
       Google      Bing    DuckDuckGo  Wikipedia
                  (+ StackOverflow + others)
          |          |          |          |
          +----------+----------+----------+
                         |  aggregated JSON results
                         v
  +-----------------------------------------------------+
  |  Ai-Router: top 5 results formatted as markdown     |
  |  Returned directly to Claude Code (no LLM pass)     |
  +-----------------------------------------------------+
```
*Figure 3 — SearXNG Web Search Flow*

## 3.3 Setup Steps

### Intel Mini #1 (10.0.1.252) — SearXNG Setup

1. Create config directory:
   ```bash
   sudo mkdir -p /opt/searxng
   ```

2. Create `settings.yml` and `docker-compose.yml` — see Section 3.4 for full contents. Save both to `/opt/searxng/`.

3. Start SearXNG:
   ```bash
   cd /opt/searxng && docker compose up -d
   ```

4. Verify locally:
   ```bash
   curl "http://localhost:8888/search?q=test&format=json"
   # Expected: JSON object with a "results" array
   # If you see "format not allowed": add "json" to the formats list in settings.yml
   ```

5. Test from the router machine:
   ```bash
   curl "http://10.0.1.252:8888/search?q=spring+boot+actuator&format=json&categories=general"
   ```

### Ai-Router (10.0.1.251) — MCP Tool Integration

#### Step 1: Add SearXNG URL to application.properties

```properties
searxng.url=http://10.0.1.252:8888
```

#### Step 2: Create WebSearchTool.java in the `tools/` package

```java
@Component
public class WebSearchTool {
    private static final Logger log = LoggerFactory.getLogger(WebSearchTool.class);
    private final String searxngUrl;
    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper mapper = new ObjectMapper();

    public WebSearchTool(@Value("${searxng.url}") String searxngUrl) {
        this.searxngUrl = searxngUrl;
    }

    public String search(String query) throws Exception {
        String url = searxngUrl + "/search?q="
            + URLEncoder.encode(query, StandardCharsets.UTF_8)
            + "&format=json&categories=general";
        HttpRequest request = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(10)).GET().build();
        HttpResponse<String> response =
            http.send(request, HttpResponse.BodyHandlers.ofString());
        JsonNode root = mapper.readTree(response.body());
        JsonNode results = root.path("results");
        StringBuilder sb = new StringBuilder(
            "### Web Search Results for: " + query + "\n\n");
        int count = 0;
        for (JsonNode result : results) {
            if (count++ >= 5) break;
            sb.append("**").append(result.path("title").asText()).append("**\n");
            sb.append(result.path("url").asText()).append("\n");
            sb.append(result.path("content").asText()).append("\n\n");
        }
        if (count == 0) sb.append("No results found.");
        log.info("WebSearchTool: '{}' -> {} results", query, count);
        return sb.toString();
    }
}
```

#### Step 3: Register `web_search` in ClusterMcpTools constructor

```java
ToolDefinition.of(
    "web_search",
    "Search the web for current information, recent news, or any topic requiring " +
    "up-to-date information not in the model's training data.",
    Map.of("query", "string"),
    (args, key) -> webSearchTool.search(arg(args, "query")),
    false   // needsNarration=false: WebSearchTool formats its own markdown
)
```

#### Step 4: Add keyword detection to ClusterMcpTools

```java
public static boolean isWebSearchRequest(String prompt) {
    String lower = prompt.toLowerCase();
    return lower.contains("search the web") || lower.contains("web search")
        || lower.contains("search online") || lower.contains("look up online")
        || lower.contains("current news") || lower.contains("latest news");
}
```

#### Step 5: Build and deploy Ai-Router as normal

```bash
./gradlew bootJar
# then scp and restart on M4 Mini per usual deploy procedure
```

## 3.4 Docker Compose (Intel Mini #1)

### `/opt/searxng/settings.yml`

> **Note:** Change `secret_key` to a random string before deploying.

```yaml
use_default_settings: true

server:
  secret_key: "change-this-to-a-long-random-string-before-deploying"
  bind_address: "0.0.0.0"
  port: 8888

search:
  safe_search: 0
  formats:
    - html
    - json

engines:
  - name: google
    engine: google
    shortcut: g
  - name: bing
    engine: bing
    shortcut: b
  - name: duckduckgo
    engine: duckduckgo
    shortcut: d
  - name: wikipedia
    engine: wikipedia
    shortcut: w
  - name: stackoverflow
    engine: stackoverflow
    shortcut: so
```

### `/opt/searxng/docker-compose.yml`

```yaml
version: '3.8'

services:
  searxng:
    image: searxng/searxng:latest
    container_name: searxng
    restart: unless-stopped
    ports:
      - "8888:8888"
    volumes:
      - ./settings.yml:/etc/searxng/settings.yml:ro
    environment:
      - SEARXNG_BASE_URL=http://10.0.1.252:8888/
    cap_drop:
      - ALL
    cap_add:
      - CHOWN
      - SETGID
      - SETUID
    logging:
      driver: "json-file"
      options:
        max-size: "1m"
        max-file: "1"

volumes: {}
```

Common commands:

```bash
cd /opt/searxng
docker compose up -d                          # start
docker compose logs -f                        # watch logs
docker compose down                           # stop
docker compose pull && docker compose up -d   # upgrade
```

## 3.5 JSON API Reference

Base URL: `GET http://10.0.1.252:8888/search`

| Parameter | Type | Required | Description |
|---|---|---|---|
| `q` | string | Yes | Search query text |
| `format` | string | Yes | Must be `json`; must be listed in settings.yml formats |
| `categories` | string | No | `general` \| `news` \| `images` \| `science` \| `it` (default: general) |
| `language` | string | No | `en` (default) |
| `time_range` | string | No | `day` \| `week` \| `month` \| `year` |
| `pageno` | integer | No | Page number, default 1 |

### Example Response

```json
{
  "query": "spring boot actuator",
  "number_of_results": 3200000,
  "results": [
    {
      "title": "Spring Boot Actuator: Production-ready Features",
      "url": "https://docs.spring.io/spring-boot/reference/actuator/",
      "content": "Spring Boot Actuator includes a number of additional features...",
      "engine": "google",
      "score": 1.0
    }
  ]
}
```

## TODO — Deferred Items

- Add `time_range` parameter to WebSearchTool so callers can request results from the last day/week/month
- Add `categories` parameter to WebSearchTool to enable news vs general vs IT-specific searches
- Result caching: embed query, store in Qdrant `search-cache` collection, return cached for cosine > 0.95
- Additional SearXNG engines: GitHub, arXiv, npm, PyPI for developer queries
- Rate limiting / circuit breaker if SearXNG is unreachable — currently throws; should return graceful "search unavailable"
