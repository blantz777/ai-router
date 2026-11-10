package com.lantz.airouter.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.tools.MissingToolArgumentsException;
import com.lantz.mcp.api.ToolDefinition;
import com.lantz.mcp.api.ToolParameter;
import com.lantz.mcpserver.config.McpToolProvider;
import com.lantz.protocol.backend.ChatTurn;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * How the router turns free text into MCP tool calls and tool results into answers, for clients
 * whose model can't do either (every client of the local agents): the keyword-dispatch path ({@link
 * KeywordToolDispatcher}) and Claude Code's synthetic {@code tool_use} / {@code tool_result} flow
 * ({@link ClusterService#chat}).
 *
 * <ul>
 *   <li>{@link #buildToolArguments}: a tool's arguments from the prompt (locations, paths, code
 *       blocks, image URLs and the image-edit marker);
 *   <li>{@link #withImageEdit}: a "that image, but…" follow-up routed to {@code generate_image}
 *       with the earlier image's URL;
 *   <li>{@link #narrationPrompt} / {@link #toolResultNarrationPrompt}: the prompt that has the fast
 *       model present a tool result.
 * </ul>
 *
 * <p>Moved here from {@code com.lantz:frontend-protocols} 2.x ({@code ProtocolUtils}) in 3.0: it is
 * the router's tool policy, not wire format.
 */
@Component
public class ToolCallSupport {

  /** Creates the helper. */
  public ToolCallSupport() {}

  // ── Tool-result narration ─────────────────────────────────────────────────

  /**
   * Builds the prompt that has the fast model turn an MCP tool result into an answer. Shared by
   * every narration path (keyword dispatch and Claude Code's {@code tool_result} follow-ups) so
   * they all word answers the same way.
   *
   * <p>The earlier wording ("provide a concise, conversational response based on this data") made
   * qwen3.5:4b open every answer with "Based on the search results…", and on most paths never
   * showed it the question, so it summarized the results instead of answering. Tested 2026-11-07 on
   * real SearXNG results: this wording removed the opener in every run and still said so plainly
   * when the results lacked the answer.
   *
   * @param question the user's question, or {@code null}/blank when there is none (e.g. a tool run
   *     after a "yes" confirmation)
   * @param toolText the tool's text result
   * @return the narration prompt
   */
  public static String narrationPrompt(String question, String toolText) {
    boolean hasQuestion = question != null && !question.isBlank();
    return (hasQuestion
            ? "Question: " + question + "\n\nInformation to answer it from:"
            : "Information:")
        + "\n\n"
        + toolText
        + "\n\n"
        + (hasQuestion
            ? "Answer the question concisely and conversationally using only this information."
            : "Present this information concisely and conversationally.")
        + " Lead with the answer itself, stated plainly as fact. Do not open with a phrase like"
        + " \"Based on the search results\" or \"According to the information\", and do not"
        + " mention that a search or tool was run. If the information does not answer the"
        + " question, say so explicitly rather than guessing.";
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
      case "generate_image" -> buildImageToolArguments(args, prompt);
      case "deep_code_review" -> args.put("code", extractCodeBlock(prompt));
      case "review_file" -> args.put("path", extractPath(prompt));
      case "review_directory" -> args.put("path", extractPath(prompt));
      case "generate_with_plan" -> args.put("description", prompt);
      default -> {
        java.util.Optional<ToolDefinition> definition =
            provider.toolDefinitions().stream()
                .filter(t -> t.name().equalsIgnoreCase(toolName))
                .findFirst();
        java.util.List<ToolParameter> params =
            definition.map(ToolDefinition::parameters).orElse(java.util.List.of());
        if (params.isEmpty()) {
          args.put("input", extractParamValue("input", prompt));
        } else {
          String firstParam = params.get(0).name();
          args.put(firstParam, extractParamValue(firstParam, prompt));
          // Only the first parameter is ever filled from free text — a tool with other
          // *required* parameters (e.g. a GitHub tool needing owner/repo alongside body) can't
          // be safely invoked from a single unstructured prompt. Surface what's missing instead
          // of dispatching a call the remote tool will reject anyway.
          java.util.List<String> stillMissing =
              params.stream().skip(1).filter(p -> !p.optional()).map(ToolParameter::name).toList();
          if (!stillMissing.isEmpty()) {
            throw new MissingToolArgumentsException(toolName, stillMissing);
          }
        }
      }
    }
    return args;
  }

  /**
   * Marker prefix {@link #withImageEdit} prepends to a prompt to force-route a detected "edit the
   * previous image" follow-up straight to {@code generate_image} with the derived source URL,
   * bypassing the generic first-parameter extraction. Mirrors {@code
   * GenerateImageTool.EDIT_MARKER_PREFIX}, whose matcher accepts any prompt carrying it.
   */
  private static final Pattern EDIT_IMAGE_MARKER =
      Pattern.compile("^\\[\\[EDIT_IMAGE_URL:(\\S+)]]\\s*(.*)$", Pattern.DOTALL);

  private static final Pattern RAW_IMAGE_URL = Pattern.compile("https?://\\S+");

  /**
   * Builds {@code generate_image} arguments, recognizing two ways an existing image can be threaded
   * through the single-string prompt pipeline:
   *
   * <ul>
   *   <li>An {@link #EDIT_IMAGE_MARKER}-prefixed prompt (added by {@link #withImageEdit} when it
   *       detects a "that image, but instead..." follow-up) — the URL becomes {@code
   *       edit_image_url} and the remaining text becomes the edit instruction.
   *   <li>A bare {@code http(s)://} URL appearing anywhere in the prompt (the user pasting a link
   *       themselves) — it becomes {@code reference_image_url} and is stripped from the descriptive
   *       prompt text.
   * </ul>
   *
   * Neither case matching falls back to the previous behavior: the whole prompt as-is.
   */
  private void buildImageToolArguments(final ObjectNode args, final String prompt) {
    final Matcher editMatcher = EDIT_IMAGE_MARKER.matcher(prompt);
    if (editMatcher.matches()) {
      args.put("edit_image_url", editMatcher.group(1));
      args.put("prompt", editMatcher.group(2).strip());
      return;
    }
    final Matcher urlMatcher = RAW_IMAGE_URL.matcher(prompt);
    if (urlMatcher.find()) {
      final String rawUrl = urlMatcher.group();
      // Trailing punctuation (sentence-ending period, closing quote/paren) is very likely part of
      // the surrounding sentence, not the URL itself.
      final String url = rawUrl.replaceAll("[.,!?)\\]}\"']+$", "");
      final String remaining =
          (prompt.substring(0, urlMatcher.start())
                  + prompt.substring(urlMatcher.start() + url.length()))
              .replaceAll("\\s{2,}", " ")
              .strip();
      args.put("reference_image_url", url);
      args.put("prompt", remaining.isEmpty() ? prompt : remaining);
      return;
    }
    args.put("prompt", prompt);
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

  // ── Image-edit follow-ups ─────────────────────────────────────────────────

  /**
   * A demonstrative reference to an existing image — "that image", "the previous one", etc. —
   * deliberately narrow (requires both a demonstrative/ordinal word AND an image-ish noun) so an
   * unrelated fresh request phrased with "instead" or "change" doesn't false-positive into edit
   * mode just because some earlier image happens to exist in the conversation.
   */
  private static final Pattern IMAGE_REFERENCE_PHRASE =
      Pattern.compile(
          "\\b(that|this|the|previous|last)\\s+(image|picture|one)\\b", Pattern.CASE_INSENSITIVE);

  /**
   * Matches the inline image Markdown {@link KeywordToolDispatcher} answers generate_image with.
   */
  private static final Pattern GENERATED_IMAGE_MARKDOWN =
      Pattern.compile("!\\[Generated image]\\((\\S+)\\)");

  /**
   * Routes a "that previous image, but instead…" follow-up to {@code generate_image}: when the
   * prompt refers back to an image and the client's history holds one this router generated (its
   * {@code ![Generated image](url)} answer), returns the prompt behind the {@link
   * #EDIT_IMAGE_MARKER}, so the tool edits that image. Clients resend the conversation, so the
   * earlier answer is right there; an edit-only phrasing like "make the sky darker instead" would
   * not match ordinary keyword detection anyway.
   *
   * @param prompt the current prompt
   * @param history the client's earlier turns, oldest first
   * @return the marked prompt, or {@code prompt} unchanged
   */
  public String withImageEdit(final String prompt, final List<ChatTurn> history) {
    if (!IMAGE_REFERENCE_PHRASE.matcher(prompt).find()) return prompt;
    for (int i = history.size() - 1; i >= 0; i--) {
      final ChatTurn turn = history.get(i);
      if (!"assistant".equals(turn.role())) continue;
      final Matcher m = GENERATED_IMAGE_MARKDOWN.matcher(turn.text());
      if (m.find()) return "[[EDIT_IMAGE_URL:" + m.group(1) + "]] " + prompt;
    }
    return prompt;
  }

  // ── Client tool results (Claude Code) ─────────────────────────────────────

  /**
   * The narration prompt for a tool result Claude Code sends back: the question it answers is the
   * user's message without a {@code "Use <tool>:"} prompt-template prefix or a {@code /mcp__…}
   * slash-command name, and a bare place name ("Tampa") asked of the weather tool becomes "What is
   * the weather in Tampa?".
   *
   * @param question the user message that led to the tool call, or {@code null}
   * @param toolResult the tool's text result
   * @return the narration prompt
   */
  public static String toolResultNarrationPrompt(final String question, final String toolResult) {
    String q = question;
    if (q != null) {
      final String stripped = q.replaceFirst("(?i)^Use [\\w_]+:\\s*", "").strip();
      if (!stripped.isEmpty()) q = stripped;
      q = q.replaceFirst("(?i)^/?mcp__[^_\\s]+__\\S+\\s+", "").strip();
    }
    if (q != null && !q.isBlank() && toolResult != null && toolResult.startsWith("# Weather for")) {
      final String lower = q.toLowerCase(Locale.ROOT);
      final boolean hasWeatherContext =
          lower.contains("weather")
              || lower.contains("forecast")
              || lower.contains("temperature")
              || lower.contains("rain")
              || lower.contains("snow")
              || lower.contains("wind")
              || lower.contains("humid")
              || lower.contains("climate");
      if (!hasWeatherContext) q = "What is the weather in " + q + "?";
    }
    return narrationPrompt(q, toolResult);
  }

  // ── Private helpers ───────────────────────────────────────────────────────

  private String extractParamValue(String paramName, String prompt) {
    if ("location".equalsIgnoreCase(paramName)) return extractLocation(prompt);
    return prompt;
  }

  private String extractLocation(String prompt) {
    String clean = prompt.replaceAll("[?!.,]+$", "").strip();
    clean = clean.replaceAll("(?i)^Use [\\w_]+:\\s*", "");
    int nl = clean.lastIndexOf('\n');
    if (nl >= 0) {
      // Use the last line — the current user question — not the first.
      // When context from a prior turn is prepended (e.g. "weather in miami?\nwhat about dallas?"),
      // the city being asked about now is on the last line.
      String last = clean.substring(nl + 1).replaceAll("[?!.,]+$", "").strip();
      if (!last.isEmpty()) clean = last;
    }
    Matcher m =
        Pattern.compile(
                "(?i)\\b(?:in|for)\\s+([A-Z][\\w \\t,'-]+?)(?:\\s+(?:today|tonight|this\\s+\\w+|tomorrow|next\\s+\\w+))?$")
            .matcher(clean);
    if (m.find()) return m.group(1).replaceAll(",+$", "").strip();
    String stripped =
        clean
            .replaceAll("(?i)^(?:and\\s+)?what about\\s+(?:in\\s+|for\\s+)?", "")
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
}
