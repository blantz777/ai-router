# Document Ingestion Pipeline Design

**Ai-Router Cluster — Automated RAG Knowledge Base Population (June 2026)**

---

## 1. Overview

This document describes a two-stage automated ingestion pipeline that:

1. **Fetches** content from websites and remote directories into a local staging area using standard tools (HTTrack, rclone, wget, RSS fetch scripts)
2. **Ingests** staged files into Qdrant via chunking, embedding, and upsert — populating the RAG knowledge base that `FastAgent` and `PlannerAgent` query at inference time

The pipeline runs on **Intel Mini #1 (10.0.1.252)**, which is freed from inference duties once the Mac Studio M2 Max takes over Planner and Coder roles. The Qdrant instance at `10.0.0.254:6334` (gRPC) is already operational and used by the router's content retriever.

---

## 2. Architecture

```
┌─────────────────────────────────────────────────────────┐
│                  Intel Mini #1  (10.0.1.252)            │
│                                                         │
│  ┌──────────────┐    ┌──────────────────────────────┐   │
│  │  Fetch Layer │    │     Ingestion Watcher        │   │
│  │              │    │                              │   │
│  │  HTTrack     │───▶│  FileWatcher (WatchService)  │   │
│  │  rclone      │    │  Parser (Tika / pandoc)      │   │
│  │  wget        │    │  Chunker (512t / 64t overlap)│   │
│  │  RSS scripts │    │  Embedder (AllMiniLmL6V2)    │   │
│  └──────────────┘    │  Qdrant Upsert (gRPC)        │   │
│         │            └──────────────┬───────────────┘   │
│         ▼                           │                   │
│   ~/ingest/staging/                 ▼                   │
│                            Qdrant  10.0.0.254:6334      │
└─────────────────────────────────────────────────────────┘
```

### Flow

1. Cron jobs trigger fetch tools on a per-source schedule
2. Fetch tools write files to `~/ingest/staging/<source-name>/`
3. Java `WatchService` detects new/modified files
4. Each file is parsed to plain text, chunked, embedded, and upserted to Qdrant
5. A hash sidecar file (`.sha256`) prevents re-ingesting unchanged content

---

## 3. Source Catalog

### 3.1 Java / Development

| Source | URL | Fetch Method | Schedule | Format |
|---|---|---|---|---|
| Java 21 API Docs | `https://docs.oracle.com/javase/21/docs/api/` | HTTrack `-r2` | Weekly | HTML |
| Spring Boot Docs | `https://docs.spring.io/spring-boot/docs/current/reference/html/` | HTTrack `-r2` | Weekly | HTML |
| Baeldung | `https://www.baeldung.com/` | HTTrack `-r2 +*.html` | Weekly | HTML |
| LangChain4j Docs | `https://docs.langchain4j.dev/` | HTTrack `-r3` | Weekly | HTML |
| Ollama Docs | `https://ollama.com/docs` | wget recursive | Weekly | HTML |

### 3.2 Apple / Mac

| Source | URL | Fetch Method | Schedule | Format |
|---|---|---|---|---|
| MacRumors | `https://www.macrumors.com/` | RSS feed | Daily | XML→TXT |
| Macworld | `https://www.macworld.com/` | RSS feed | Daily | XML→TXT |
| Apple Developer Docs | `https://developer.apple.com/documentation/` | HTTrack scoped | Weekly | HTML |
| 9to5Mac | `https://9to5mac.com/` | RSS feed | Daily | XML→TXT |
| AppleInsider | `https://appleinsider.com/` | RSS feed | Daily | XML→TXT |

### 3.3 Sci-Fi

| Source | URL | Fetch Method | Schedule | Format |
|---|---|---|---|---|
| Memory Alpha (Star Trek) | `https://memory-alpha.fandom.com/wiki/` | HTTrack scoped | Monthly | HTML |
| Wookieepedia (Star Wars) | `https://starwars.fandom.com/wiki/` | HTTrack scoped | Monthly | HTML |
| Tor.com | `https://www.tor.com/` | HTTrack `-r2` | Weekly | HTML |
| Sci-Fi Stack Exchange | `https://scifi.stackexchange.com/` | Data dump (archive.org) | Monthly | XML |
| TV Tropes | `https://tvtropes.org/pmwiki/pmwiki.php/Main/` | HTTrack scoped | Monthly | HTML |

> **Note on fandom wikis:** Scope HTTrack to the `/wiki/` namespace only. Exclude `Special:`, `User:`, `Talk:`, `File:`, and `Template:` namespaces to avoid non-content pages bloating the index.

### 3.4 Current News

| Source | URL | Fetch Method | Schedule | Format |
|---|---|---|---|---|
| Reuters | `https://feeds.reuters.com/reuters/topNews` | RSS feed | Every 4h | XML→TXT |
| AP News | `https://apnews.com/` | wget scoped | Daily | HTML |
| Ars Technica | `https://feeds.arstechnica.com/arstechnica/index` | RSS feed | Daily | XML→TXT |
| BBC News | `https://feeds.bbci.co.uk/news/rss.xml` | RSS feed | Daily | XML→TXT |

### 3.5 Entertainment News

| Source | URL | Fetch Method | Schedule | Format |
|---|---|---|---|---|
| Variety | `https://variety.com/` | HTTrack `-r1` | Daily | HTML |
| Rotten Tomatoes | `https://www.rottentomatoes.com/` | HTTrack `-r1` | Weekly | HTML |
| IMDB | `https://datasets.imdbws.com/` | Direct download (TSV) | Monthly | TSV |
| Hollywood Reporter | `https://www.hollywoodreporter.com/` | RSS feed | Daily | XML→TXT |
| Deadline | `https://deadline.com/` | RSS feed | Daily | XML→TXT |

> **Note on IMDB:** Do not crawl imdb.com — they block scrapers. Instead, use their free public datasets at `datasets.imdbws.com`. Files include `title.basics.tsv.gz` (titles, genres, year) and `title.principals.tsv.gz` (cast). These are TSV and need a custom parser in the ingestion watcher.

---

## 4. Fetch Layer

### 4.1 HTTrack (Site Mirroring)

Install: `brew install httrack` (or `apt install httrack` on the Intel Mini running Linux)

```bash
# Example: Spring Boot docs
httrack "https://docs.spring.io/spring-boot/docs/current/reference/html/" \
  -O ~/ingest/staging/spring-docs \
  -r2 \
  +*.html -*.css -*.js -*.png -*.jpg -*.gif \
  --mirror \
  --robots=0

# Example: Memory Alpha (Star Trek wiki) — scoped to /wiki/ namespace
httrack "https://memory-alpha.fandom.com/wiki/Main_Page" \
  -O ~/ingest/staging/memory-alpha \
  -r3 \
  "+memory-alpha.fandom.com/wiki/*" \
  "-memory-alpha.fandom.com/wiki/Special:*" \
  "-memory-alpha.fandom.com/wiki/User:*" \
  "-memory-alpha.fandom.com/wiki/Talk:*" \
  --mirror
```

### 4.2 RSS Feed Fetcher (Java or shell)

A simple shell script using `curl` + `xmllint` to extract article text from RSS feeds:

```bash
#!/bin/bash
# fetch-rss.sh <feed-url> <output-dir>
FEED=$1
OUTDIR=$2
mkdir -p "$OUTDIR"
DATE=$(date +%Y%m%d_%H%M)
curl -s "$FEED" | xmllint --xpath "//item/title/text() | //item/description/text()" - \
  > "$OUTDIR/feed_${DATE}.txt" 2>/dev/null
```

For richer article body extraction, use a Java RSS parser (Rome library) in the ingestion service itself.

### 4.3 rclone (Remote Directories — S3, Drive, SFTP, SMB)

```bash
# Install
brew install rclone

# Configure a remote (interactive)
rclone config

# Sync a remote directory to staging
rclone sync remote:path/to/docs ~/ingest/staging/remote-docs \
  --include "*.pdf" --include "*.md" --include "*.txt" --include "*.docx"

# Ongoing incremental sync (cron-friendly)
rclone copy remote:path/to/docs ~/ingest/staging/remote-docs \
  --include "*.pdf" --include "*.md" \
  --transfers=4 \
  --log-level INFO
```

Supported remotes include: S3, Google Drive, Dropbox, OneDrive, SFTP, SMB/CIFS, WebDAV, Box, Azure Blob, and 60+ others.

### 4.4 wget (Scoped Site Sections)

```bash
wget --recursive \
     --no-parent \
     --accept "*.html,*.pdf,*.md,*.txt" \
     --reject "*.css,*.js,*.png,*.jpg,*.gif,*.svg" \
     --convert-links \
     --directory-prefix=~/ingest/staging/apnews \
     --wait=1 \
     https://apnews.com/hub/technology
```

### 4.5 IMDB Dataset Download

```bash
#!/bin/bash
# fetch-imdb.sh
OUTDIR=~/ingest/staging/imdb
mkdir -p "$OUTDIR"
for file in title.basics title.ratings title.principals; do
  curl -L "https://datasets.imdbws.com/${file}.tsv.gz" \
    | gunzip > "$OUTDIR/${file}.tsv"
done
```

---

## 5. Ingestion Watcher Service

A lightweight Spring Boot application running on Intel Mini #1 that watches the staging directory and ingests new/changed files.

### 5.1 Dependencies (build.gradle)

```groovy
implementation 'dev.langchain4j:langchain4j:1.0.0-beta1'
implementation 'dev.langchain4j:langchain4j-embeddings-all-minilm-l6-v2:1.0.0-beta1'
implementation 'dev.langchain4j:langchain4j-qdrant:1.0.0-beta1'
implementation 'org.apache.tika:tika-core:2.9.2'
implementation 'org.apache.tika:tika-parsers-standard-package:2.9.2'
implementation 'com.rometools:rome:2.1.0'          // RSS parsing
implementation 'org.springframework.boot:spring-boot-starter'
```

### 5.2 Key Components

**FileWatcher** — uses Java `WatchService` to monitor `~/ingest/staging/` recursively:

```java
@Component
public class StagingDirectoryWatcher {
    private final IngestionService ingestionService;

    @PostConstruct
    public void start() {
        WatchService watcher = FileSystems.getDefault().newWatchService();
        Path staging = Path.of(System.getProperty("user.home"), "ingest", "staging");
        // Register all subdirectories recursively
        Files.walk(staging).filter(Files::isDirectory)
             .forEach(p -> p.register(watcher, ENTRY_CREATE, ENTRY_MODIFY));
        // Poll loop in virtual thread
        Thread.ofVirtual().start(() -> pollLoop(watcher));
    }
}
```

**ChangeDetector** — SHA-256 sidecar files prevent re-ingesting unchanged content:

```java
public boolean hasChanged(Path file) {
    Path sidecar = file.resolveSibling(file.getFileName() + ".sha256");
    String current = sha256(file);
    if (Files.exists(sidecar) && Files.readString(sidecar).equals(current)) return false;
    Files.writeString(sidecar, current);
    return true;
}
```

**DocumentParser** — Apache Tika handles HTML, PDF, DOCX, TXT, TSV uniformly:

```java
public String parse(Path file) {
    AutoDetectParser parser = new AutoDetectParser();
    BodyContentHandler handler = new BodyContentHandler(-1); // no size limit
    Metadata metadata = new Metadata();
    try (InputStream stream = Files.newInputStream(file)) {
        parser.parse(stream, handler, metadata);
        return handler.toString();
    }
}
```

**Chunker** — 512-token window, 64-token overlap (matches existing retriever config):

```java
DocumentSplitter splitter = DocumentSplitters.recursive(512, 64, new OpenAiTokenizer());
List<TextSegment> segments = splitter.split(Document.from(text));
```

**Embedder** — AllMiniLmL6V2 (in-process, no external service needed):

```java
EmbeddingModel embeddingModel = new AllMiniLmL6V2EmbeddingModel();
List<Embedding> embeddings = embeddingModel.embedAll(segments).content();
```

**Qdrant Upsert** — writes to the existing `documents` collection:

```java
EmbeddingStore<TextSegment> store = QdrantEmbeddingStore.builder()
    .host("10.0.0.254")
    .port(6334)
    .collectionName("documents")
    .build();
store.addAll(embeddings, segments);
```

### 5.3 Source Tagging

Each `TextSegment` should carry metadata so the retriever can filter by source category:

```java
Metadata meta = new Metadata()
    .put("source", "memory-alpha")
    .put("category", "scifi")
    .put("url", originalUrl)
    .put("ingested_at", Instant.now().toString());
TextSegment segment = TextSegment.from(chunk, meta);
```

---

## 6. Cron Schedule

Add to `crontab -e` on Intel Mini #1:

```cron
# News RSS — every 4 hours
0 */4 * * *  ~/ingest/scripts/fetch-rss.sh https://feeds.reuters.com/reuters/topNews ~/ingest/staging/reuters
0 */4 * * *  ~/ingest/scripts/fetch-rss.sh https://feeds.bbci.co.uk/news/rss.xml ~/ingest/staging/bbc
0 */4 * * *  ~/ingest/scripts/fetch-rss.sh https://feeds.arstechnica.com/arstechnica/index ~/ingest/staging/arstechnica

# Mac / Apple RSS — daily
0 7 * * *    ~/ingest/scripts/fetch-rss.sh https://www.macrumors.com/macrumors.xml ~/ingest/staging/macrumors
0 7 * * *    ~/ingest/scripts/fetch-rss.sh https://www.macworld.com/feed ~/ingest/staging/macworld
0 7 * * *    ~/ingest/scripts/fetch-rss.sh https://9to5mac.com/feed/ ~/ingest/staging/9to5mac
0 7 * * *    ~/ingest/scripts/fetch-rss.sh https://appleinsider.com/rss/news/ ~/ingest/staging/appleinsider

# Entertainment RSS — daily
0 8 * * *    ~/ingest/scripts/fetch-rss.sh https://deadline.com/feed/ ~/ingest/staging/deadline
0 8 * * *    ~/ingest/scripts/fetch-rss.sh https://www.hollywoodreporter.com/feed/ ~/ingest/staging/thr

# Site mirrors — weekly (Sunday 2am)
0 2 * * 0    httrack ... ~/ingest/staging/spring-docs
0 2 * * 0    httrack ... ~/ingest/staging/langchain4j-docs
0 2 * * 0    httrack ... ~/ingest/staging/baeldung

# Fandom wikis — monthly (1st of month, 3am)
0 3 1 * *    httrack ... ~/ingest/staging/memory-alpha
0 3 1 * *    httrack ... ~/ingest/staging/wookieepedia

# IMDB datasets — monthly
0 4 1 * *    ~/ingest/scripts/fetch-imdb.sh
```

---

## 7. Qdrant Collection Strategy

### Option A — Single Collection (current)
All content in the existing `documents` collection. Simplest. Retriever filters by metadata `category` field. No code changes to the router.

### Option B — Per-Category Collections
Separate collections: `docs-dev`, `docs-scifi`, `docs-news`, `docs-mac`, `docs-entertainment`. More control over retrieval scope; requires router changes to select the right collection per query intent.

**Recommendation:** Start with Option A (single collection + metadata tags). Migrate to Option B if retrieval relevance degrades from volume.

---

## 8. Router Integration

No immediate code changes are required — the existing `ContentRetriever` in the router already queries Qdrant and injects relevant segments into agent context. As the knowledge base grows, tune these values in `application.properties`:

```properties
retriever.rag.max-results=8       # increase if answers feel incomplete
retriever.rag.min-score=0.65      # lower if too many queries return nothing
retriever.planner.max-results=5   # planner needs fewer, higher-quality hits
retriever.planner.min-score=0.72
```

To enable category-aware retrieval later, the `FastAgent` system message can be updated to specify which source categories are relevant to the current query.

---

## 9. Deployment Steps

1. Set up `~/ingest/staging/` directory tree on Intel Mini #1
2. Install HTTrack, rclone, wget: `sudo apt install httrack wget` + rclone install script
3. Copy fetch scripts to `~/ingest/scripts/` and `chmod +x`
4. Configure rclone remotes if using any cloud/SFTP sources: `rclone config`
5. Run initial fetches manually to validate output before scheduling
6. Build and deploy the Ingestion Watcher Spring Boot app to Intel Mini #1
7. Set up crontab entries
8. Monitor Qdrant collection size: `GET http://10.0.0.254:6333/collections/documents`
9. Verify RAG responses improve in quality via `review_file` and chat queries

---

## 10. Future Enhancements

- **Rome RSS library** in the watcher service for richer article body extraction (vs. raw feed description fields)
- **Incremental fandom wiki sync** using the MediaWiki API (`action=query&list=recentchanges`) to fetch only pages changed since last run — avoids full re-crawl monthly
- **IMDB TSV parser** — custom Tika parser or pre-processor that joins `title.basics` + `title.principals` into coherent per-title documents before chunking
- **Prometheus metrics** on ingestion rate, chunk count, embedding latency — feeds into Grafana alongside router metrics
- **Dead-link detector** — periodic check that crawled URLs still return 200; prune stale segments from Qdrant by metadata `url` field
