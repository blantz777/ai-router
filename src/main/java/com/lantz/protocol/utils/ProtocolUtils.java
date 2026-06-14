package com.lantz.protocol.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.mcpserver.config.McpToolProvider;
import com.lantz.protocol.interfaces.LocalConfig;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingClass;
import org.springframework.stereotype.Component;

/**
 * Shared protocol utilities: Ollama streaming infrastructure and MCP tool argument/result helpers
 * used across the Anthropic, Ollama, and OpenAI service paths.
 */
@Component
@ConditionalOnMissingClass("com.lantz.protocol.ProtocolUtils")
public class ProtocolUtils {

  private static final Logger log = LoggerFactory.getLogger(ProtocolUtils.class);

  @Value("${ollama.stream.max-turns:30}")
  private int ollamaMaxTurns;

  @Value("${ollama.stream.num-ctx:32768}")
  private int ollamaNumCtx;

  private final LocalConfig localConfig;
  private final ObjectMapper mapper = new ObjectMapper();

  /**
   * Creates a {@code ProtocolUtils} bound to the given deployment configuration.
   *
   * @param localConfig deployment-specific configuration used for model URL, name, and timeout
   */
  public ProtocolUtils(LocalConfig localConfig) {
    this.localConfig = localConfig;
  }

  // ── Ollama streaming ──────────────────────────────────────────────────────

  /** Token-stream callback passed to {@link #ollamaStream}. */
  @FunctionalInterface
  public interface ChunkHandler {
    /**
     * Receives one token chunk from the stream.
     *
     * @param text the token text (may be empty on the final done=true call)
     * @param done {@code true} on the final chunk
     * @throws IOException if writing to the response stream fails
     */
    void handle(String text, boolean done) throws IOException;
  }

  /**
   * Opens a streaming {@code /api/chat} call to Ollama, invokes {@code handler} for each token, and
   * returns the total token count.
   *
   * @param prompt the user prompt to send
   * @param handler callback invoked for each token and the final done marker
   * @return the number of non-empty token chunks received
   * @throws Exception if the HTTP call fails or the stream cannot be read
   */
  public int ollamaStream(String prompt, ChunkHandler handler) throws Exception {
    ObjectNode sysMsg =
        mapper
            .createObjectNode()
            .put("role", "system")
            .put("content", localConfig.getSystemMessage());
    ObjectNode userMsg = mapper.createObjectNode().put("role", "user").put("content", prompt);
    ArrayNode messages = mapper.createArrayNode().add(sysMsg).add(userMsg);
    return ollamaStream(messages, handler);
  }

  public int ollamaStream(ArrayNode messages, ChunkHandler handler) throws Exception {
    return ollamaStream(messages, null, handler);
  }

  public int ollamaStream(ArrayNode messages, String modelOverride, ChunkHandler handler)
      throws Exception {
    String url = localConfig.getDefaultModelUrl();
    String model =
        (modelOverride != null && !modelOverride.isBlank())
            ? modelOverride
            : localConfig.getDefaultModelName();
    long timeout = parseTimeoutSecs(localConfig.getDefaultModelTimeout(), 180);

    // Separate system message from conversation turns.
    boolean hasSystem =
        !messages.isEmpty() && "system".equals(messages.get(0).path("role").asText(""));
    ArrayNode turns = mapper.createArrayNode();
    int msgStart = hasSystem ? 1 : 0;
    for (int i = msgStart; i < messages.size(); i++) turns.add(messages.get(i));

    // Keep only the most recent turns to avoid overwhelming small models with long history.
    // Always keep an even number (user+assistant pairs) so the last message is from the user.
    int maxTurns = ollamaMaxTurns;
    if (turns.size() > maxTurns) {
      int drop = turns.size() - maxTurns;
      // drop must be even to preserve user/assistant pairing
      if (drop % 2 != 0) drop++;
      ArrayNode trimmed = mapper.createArrayNode();
      for (int i = drop; i < turns.size(); i++) trimmed.add(turns.get(i));
      turns = trimmed;
    }

    // Prepend system message.
    ArrayNode finalMessages = mapper.createArrayNode();
    finalMessages.add(
        mapper
            .createObjectNode()
            .put("role", "system")
            .put("content", localConfig.getSystemMessage()));
    finalMessages.addAll(turns);

    log.info(
        "OllamaStream → {} model={} messages={} (history turns={})",
        url,
        model,
        finalMessages.size(),
        turns.size());

    ObjectNode body = mapper.createObjectNode();
    body.put("model", model);
    body.set("messages", finalMessages);
    body.put("stream", true);
    body.putObject("options").put("num_ctx", ollamaNumCtx).put("num_predict", 2048);

    long start = System.currentTimeMillis();

    HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    HttpRequest request =
        HttpRequest.newBuilder()
            .uri(URI.create(url + "/api/chat"))
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(timeout))
            .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
            .build();

    HttpResponse<InputStream> response =
        client.send(request, HttpResponse.BodyHandlers.ofInputStream());
    if (response.statusCode() != 200)
      throw new IllegalStateException("Ollama returned HTTP " + response.statusCode());

    int tokenCount = 0;
    try (BufferedReader reader =
        new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
      String line;
      while ((line = reader.readLine()) != null) {
        if (line.isBlank()) continue;
        try {
          JsonNode chunk = mapper.readTree(line);
          boolean done = chunk.path("done").asBoolean(false);
          String text = chunk.path("message").path("content").asText("");
          if (!done && !text.isEmpty()) tokenCount++;
          handler.handle(text, done);
        } catch (Exception e) {
          log.warn("OllamaStream: failed to parse chunk: {}", e.getMessage());
        }
      }
    }
    log.info("OllamaStream ← {} tokens in {}ms", tokenCount, System.currentTimeMillis() - start);
    return tokenCount;
  }

  // ── MCP tool argument construction ────────────────────────────────────────

  /**
   * Builds the tool input JSON for the given tool name by extracting the relevant content from the
   * natural-language prompt.
   *
   * @param om the Jackson mapper used to build the result node
   * @param provider the MCP tool provider used to look up parameter names for unknown tools
   * @param toolName the MCP tool name (e.g. {@code "generate_image"})
   * @param prompt the user prompt from which argument values are extracted
   * @return a JSON object containing the tool arguments keyed by parameter name
   */
  public ObjectNode buildToolArguments(
      ObjectMapper om, McpToolProvider provider, String toolName, String prompt) {
    ObjectNode args = om.createObjectNode();
    switch (toolName) {
      case "generate_image" -> args.put("prompt", prompt);
      case "deep_code_review" -> args.put("code", extractCodeBlock(prompt));
      case "review_file" -> args.put("path", extractPath(prompt));
      case "review_directory" -> args.put("path", extractPath(prompt));
      case "generate_with_plan" -> args.put("description", prompt);
      default -> {
        String paramName =
            provider.toolDefinitions().stream()
                .filter(t -> t.name().equalsIgnoreCase(toolName))
                .findFirst()
                .flatMap(
                    td ->
                        td.parameters().isEmpty()
                            ? java.util.Optional.empty()
                            : java.util.Optional.of(td.parameters().get(0).name()))
                .orElse("input");
        args.put(paramName, extractParamValue(paramName, prompt));
      }
    }
    return args;
  }

  /**
   * Extracts plain text from an MCP tool result content array.
   *
   * @param result the {@code content} array from the MCP tool result
   * @return concatenated text content from all {@code type:"text"} items
   */
  public String extractTextFromToolResult(ArrayNode result) {
    StringBuilder sb = new StringBuilder();
    for (JsonNode item : result)
      if ("text".equals(item.path("type").asText())) sb.append(item.path("text").asText(""));
    return sb.toString();
  }

  // ── Private helpers ───────────────────────────────────────────────────────

  private String extractParamValue(String paramName, String prompt) {
    if ("location".equalsIgnoreCase(paramName)) return extractLocation(prompt);
    return prompt;
  }

  private String extractLocation(String prompt) {
    String clean = prompt.replaceAll("[?!.,]+$", "").strip();
    clean = clean.replaceAll("(?i)^Use [\\w_]+:\\s*", "");
    int nl = clean.indexOf('\n');
    if (nl >= 0) {
      String f = clean.substring(0, nl).strip();
      if (!f.isEmpty()) clean = f;
    }
    Matcher m =
        Pattern.compile(
                "(?i)\\b(?:in|for)\\s+([A-Z][\\w \\t,'-]+?)(?:\\s+(?:today|tonight|this\\s+\\w+|tomorrow|next\\s+\\w+))?$")
            .matcher(clean);
    if (m.find()) return m.group(1).replaceAll(",+$", "").strip();
    String stripped =
        clean
            .replaceAll("(?i)^(what(?:'s| is) the |how is the |is it going to |will it )", "")
            .replaceAll(
                "(?i)^(weather|forecast|temperature|rain|snow|climate)\\s+(today\\s+|tonight\\s+)?",
                "")
            .replaceAll("(?i)^(in|for)\\s+", "")
            .strip();
    return stripped.isEmpty() ? prompt : stripped;
  }

  private String extractCodeBlock(String prompt) {
    Matcher m = Pattern.compile("```(?:\\w+)?\\n?(.*?)```", Pattern.DOTALL).matcher(prompt);
    return m.find() ? m.group(1).strip() : prompt;
  }

  private String extractPath(String prompt) {
    // Strip XML-tagged injections (e.g. <local-command-caveat>…</local-command-caveat>)
    // that Claude Code injects around shell-command output before any path matching.
    String clean = prompt.replaceAll("(?s)<[\\w-]+>.*?</[\\w-]+>", " ").strip();

    // Explicit keyword pattern: "review directory: <path>" / "review_directory <path>"
    Matcher keyword =
        Pattern.compile("(?i)review[_ ](?:directory|file)[:\\s]+([^\\s]+)").matcher(clean);
    if (keyword.find()) return keyword.group(1);

    // Relative path starting with ./ or ../ — must be matched before the absolute
    // pattern so the leading dot is not consumed by the /… branch.
    Matcher rel = Pattern.compile("(\\.{1,2}/[\\w.~-]+(?:/[\\w.~-]+)*)").matcher(clean);
    if (rel.find()) return rel.group(1);

    // Absolute or home-relative path with at least two segments (/a/b or ~/a/b).
    // Single-word pseudo-paths like /local-command-caveat are excluded by requiring
    // at least one additional segment after the first component.
    Matcher abs =
        Pattern.compile("(~/[\\w.~-]+(?:/[\\w.~-]+)*|/[\\w.~-]+(?:/[\\w.~-]+)+)").matcher(clean);
    if (abs.find()) return abs.group(1);

    // Nothing recognisable found — return empty string so the tool reports a clean
    // "path is required" error rather than passing a multi-KB blob as the path.
    return "";
  }

  private static long parseTimeoutSecs(String value, long fallback) {
    if (value != null && value.endsWith("s")) {
      try {
        return Long.parseLong(value.substring(0, value.length() - 1));
      } catch (NumberFormatException ignored) {
      }
    }
    return fallback;
  }
}
