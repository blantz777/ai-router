# Image Analysis Tools — Design

**Status:** Design — pending implementation. *2026-11-10:* still not built (no `describe_image` / `generate_described_image` tools). Images in chat are already handled by the vision route (`VisionRouteHandler`); mini1/moondream2 below are stale — a revival would use the vision backend instead.  
**Depends on:** Intel Mac Mini #1 (10.0.1.252) with Ollama + moondream2, router image generation pipeline  
**Related:** `Retired_Hardware_Reuse_Design.docx` (section 3.3), `cluster-m2-ultra-consolidation.md`

---

## 1. Overview

Two new MCP tools close the cluster's image understanding gap:

| Tool | Input | Output |
|---|---|---|
| `describe_image` | Image URL (http/https/file://) | Text description from moondream2 |
| `generate_described_image` | Text prompt | Generated image URL + description |

The cluster can already generate images (`generate_image` via flux2-klein on the M4 Mini) but has no way to interpret them. `describe_image` adds that capability — describing screenshots, reading diagrams, OCR-ing text in images, and sanity-checking generated output. `generate_described_image` chains both operations in one tool call.

---

## 2. Architecture: Built Into the Router

These tools live in the router's `ClusterMcpTools` (new `ToolDefinition` entries + implementation classes in `net.blantz.airouter.tools`), **not** as a standalone MCP server.

**Why not a standalone server:**
- Both tools are fully stateless — no workspace, no state between calls (unlike git-agent, which maintains bare clone caches across calls)
- The router already calls remote Ollama endpoints over the LAN (M2 Max for critics, Ultra for Coder/Planner). Mini1 is just another remote Ollama entry
- `generate_described_image` chains two operations that are already inside the router — orchestrating them in the router avoids an extra network hop through a middleman service
- A standalone Spring Boot service on mini1 (a Linux Intel box) would require JAR deployment, service management, and the full `mcpserver` library stack for what is one stateless HTTP call

**What mini1 provides:** Ollama with moondream2 loaded. Nothing else is required on mini1 beyond `ollama serve` running and bound to the LAN.

---

## 3. Infrastructure

### 3.1 Vision node: Intel Mac Mini #1 (10.0.1.252)

Mini1 already runs SearXNG, Prometheus, and the RAG ingest pipeline. Ollama is installed but the server is currently stopped (not needed for the other services). Starting it adds the vision capability with minimal resource impact.

**Model:** `moondream2` — ~1.8B parameters, ~1.1 GB on disk. Fast for vision inference on CPU (~2–4 tok/s). Suitable for description, OCR, and basic visual Q&A.

```bash
# On mini1 — one-time setup
ollama pull moondream2

# Bind Ollama to LAN so the router can reach it, and keep model resident
sudo systemctl edit ollama
```

Add to the systemd drop-in:
```ini
[Service]
Environment="OLLAMA_KEEP_ALIVE=-1"
Environment="OLLAMA_HOST=0.0.0.0:11434"
```

```bash
sudo systemctl daemon-reload && sudo systemctl restart ollama
```

Add `http://10.0.1.252:11434` to `warmup.nodes` in `application.properties` so moondream2 stays loaded at startup alongside the other cluster models.

### 3.2 Image fetch: handled by the router

The router resolves the URL and fetches image bytes before calling mini1's Ollama. This means:
- `http://` / `https://` — router makes an HTTP GET
- `file://` — router reads the local file path on the M4 Mini (useful for images already on the router host, e.g. in `/tmp/ai-router-images/`)

The image bytes are base64-encoded and sent to mini1 via Ollama's `/api/generate` `images` array.

---

## 4. Tool Definitions

### 4.1 `describe_image`

**Purpose:** Return a text description of any image reachable by URL.

**Input parameters:**

| Parameter | Type | Description |
|---|---|---|
| `url` | string | Image URL — `http://`, `https://`, or `file:///path/to/image` |

**Output:** Plain-text description from moondream2.

**Pipeline:**

```
1. Parse URL scheme
   ├── http:// / https://  → HttpClient GET → image bytes
   └── file://             → Files.readAllBytes(Path.of(uri)) → image bytes

2. Base64-encode image bytes

3. POST http://10.0.1.252:11434/api/generate
   {
     "model": "moondream2",
     "prompt": "Describe this image in detail. Include any visible text, objects, layout, and colour.",
     "images": ["<base64>"],
     "stream": false
   }

4. Return response.response (plain text description)
```

**Prompt detection keywords** (for `ClusterMcpTools.findMcpTool()`):
`describe image`, `what is in this image`, `what does this image show`, `analyse this image`,
`read this image`, `what's in this`, `ocr`, `screenshot`, `describe.*http`, `describe.*file`

---

### 4.2 `generate_described_image`

**Purpose:** Generate an image from a prompt and immediately describe it — a single tool call that returns both the image URL and a human-readable account of what was generated.

**Input parameters:**

| Parameter | Type | Description |
|---|---|---|
| `prompt` | string | Plain-English description of the image to generate |

**Output:** Markdown block containing the image URL and description.

**Pipeline:**

```
1. Call GenerateImageTool.generateImage(prompt)
   → applies SCS prompt enhancement (qwen2.5:7b on M4 Mini)
   → calls flux2-klein:4b on M4 Mini Ollama
   → saves PNG to /tmp/ai-router-images/{uuid}.png
   → returns image URL  http://10.0.1.251:8080/images/{uuid}.png

2. Call DescribeImageTool.describeImage(imageUrl)
   → router fetches the PNG from its own image server via HTTP
   → sends to moondream2 on mini1
   → returns text description

3. Return:
   Image: http://10.0.1.251:8080/images/{uuid}.png

   Description: {moondream2 output}
```

**Why chain via URL not in-memory bytes:** `GenerateImageTool` already saves the PNG to disk and serves it over HTTP. Using the URL for the describe step keeps the two tools independent and makes the image URL available in the response regardless of whether the description succeeds.

**Prompt detection keywords:**
`generate and describe`, `create.*image.*describe`, `make.*image.*describe`, `generate.*then describe`

---

## 5. Configuration

### 5.1 `application.properties` additions

```properties
# ── Vision node (Intel Mini #1) ──────────────────────────────────────────────
cluster.vision.base-url=http://10.0.1.252:11434
cluster.vision.model=moondream2
cluster.vision.timeout=PT2M

# ── Add mini1 to model warmup ─────────────────────────────────────────────────
# (append to existing warmup.nodes list)
warmup.nodes[n]=http://10.0.1.252:11434
```

### 5.2 `ClusterConfig.java` additions

```java
@Value("${cluster.vision.base-url}")
private String visionBaseUrl;

@Value("${cluster.vision.model}")
private String visionModel;

@Bean
public OllamaChatModel visionModel() {
    return OllamaChatModel.builder()
        .baseUrl(visionBaseUrl)
        .modelName(visionModel)
        .timeout(Duration.ofMinutes(2))
        .build();
}
```

---

## 6. Implementation

### 6.1 Source layout

```
src/main/java/net/blantz/airouter/tools/
├── DescribeImageTool.java        describe_image — URL fetch → base64 → moondream2
└── GenerateDescribedImageTool.java  generate_described_image — generate_image + describe_image
```

### 6.2 `DescribeImageTool.java` (sketch)

```java
@Component
public class DescribeImageTool {

    private final String visionBaseUrl;
    private final String visionModel;
    private final HttpClient httpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .build();

    public String describeImage(String url) throws IOException, InterruptedException {
        byte[] imageBytes = fetchBytes(url);
        String base64 = Base64.getEncoder().encodeToString(imageBytes);

        String body = """
            {"model":"%s","prompt":"Describe this image in detail. Include any visible text, objects, layout, and colour.","images":["%s"],"stream":false}
            """.formatted(visionModel, base64);

        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create(visionBaseUrl + "/api/generate"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .timeout(Duration.ofMinutes(2))
            .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        // parse response.response field from JSON
        return parseResponse(response.body());
    }

    private byte[] fetchBytes(String url) throws IOException, InterruptedException {
        URI uri = URI.create(url);
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            return Files.readAllBytes(Path.of(uri));
        }
        HttpRequest request = HttpRequest.newBuilder()
            .uri(uri)
            .GET()
            .timeout(Duration.ofSeconds(30))
            .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray()).body();
    }
}
```

**Note:** Uses `java.net.http.HttpClient` with `HTTP_1_1` forced — same pattern as `GenerateImageTool`, which avoids silent response drops from Ollama's HTTP/2 implementation on large payloads.

### 6.3 `ClusterMcpTools.java` additions

In the constructor, alongside the existing internal tools:

```java
ToolDefinition.of(
    "describe_image",
    "Describe the contents of an image at a URL. Accepts http://, https://, or file:// URLs. " +
    "Returns a detailed text description including visible text, objects, layout, and colours.",
    Map.of("url", "string"),
    List.of("url"),
    DescribeImageTool::isDescribeImageRequest
),
ToolDefinition.of(
    "generate_described_image",
    "Generate an image from a text prompt and return both the image URL and a description of " +
    "what was generated. Combines image generation (flux2-klein) and image analysis (moondream2) " +
    "in one call.",
    Map.of("prompt", "string"),
    List.of("prompt"),
    GenerateDescribedImageTool::isGenerateDescribedImageRequest
)
```

---

## 7. Tool Names (as seen by Claude Code)

```
mcp__private-cluster__describe_image
mcp__private-cluster__generate_described_image
```

---

## 8. Invocation Examples

**Describe a generated image (chaining):**
> "Generate an image of a sunset over a lake, then describe it."

Claude Code calls `generate_described_image` with `prompt="sunset over a lake"`. Returns URL + description in one response.

**Describe an existing cluster image:**
> "Describe what's in http://10.0.1.251:8080/images/abc123.png"

Claude Code calls `describe_image` with that URL.

**Describe a file already on the router host:**
> "Describe the image at file:///tmp/ai-router-images/abc123.png"

`file://` paths resolve on the M4 Mini (router host), not on the user's local machine. The main practical case is images previously generated by `generate_image`, which are already saved to `/tmp/ai-router-images/` on the router. For images on the user's local machine there is no supported path — use `http://` or `https://` if the image is reachable over the LAN, or use `generate_described_image` if the goal is to generate and immediately describe.

**OCR / screenshot reading:**
> "What text is visible in this screenshot? http://..."

Claude Code calls `describe_image`; moondream2 returns a description including any readable text.

---

## 9. Considerations

- **moondream2 is CPU-only on mini1** — expect 2–4 tok/s. A short description (3–5 sentences) takes roughly 15–30 s. Fine for an async MCP tool; users should not expect instant results.
- **file:// scope** — file paths resolve on the M4 Mini (router host), not the user's local client machine. Useful only for files already on the router (e.g. images in `/tmp/ai-router-images/`). Files on the user's Mac are not reachable via `file://`; they must be served over HTTP/HTTPS first.
- **No base64 input parameter** — Claude Code cannot relay a pasted image as base64 to an MCP tool (images are processed as vision input to the model, not as raw bytes Claude can re-serialize). URL-only is the correct interface.
- **`generate_described_image` fail behaviour** — if image generation succeeds but description fails, return the URL with an error note rather than failing the whole tool call. The generated image is already saved and should not be lost.
- **Prompt enhancement carry-through** — `generate_described_image` runs the full `GenerateImageTool` pipeline including SCS prompt enhancement. The enhanced prompt is included in the log but not in the tool's return value (same behaviour as standalone `generate_image`).
