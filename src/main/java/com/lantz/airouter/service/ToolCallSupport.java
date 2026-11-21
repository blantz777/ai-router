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
    if ("generate_image".equals(toolName)) {
      buildImageToolArguments(args, prompt);
    } else {
      fillByParameterName(args, provider, toolName, prompt);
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
   * Matches the inline image Markdown {@link KeywordToolDispatcher} answers generate_image with;
   * its alt text is the image's caption, or "Generated image" when there is none.
   */
  private static final Pattern GENERATED_IMAGE_MARKDOWN =
      Pattern.compile("!\\[[^\\]\\n]*]\\((\\S+)\\)");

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

  /**
   * Fills a tool's arguments by parameter name, from the typed words of the prompt (attached code
   * left out, {@link ToolMatchText}):
   *
   * <ul>
   *   <li>{@code location} — the place asked about;
   *   <li>{@code ref} — a {@code repo:branch[:path]} token (git-agent's tools);
   *   <li>{@code description} — the typed text without the ref;
   *   <li>{@code baseName} — the name after "called" / "named" ({@code create_app});
   *   <li>{@code name} — the same, else a {@code -api}/{@code -web}/{@code -mobile} repo name
   *       ({@code enhance_app});
   *   <li>{@code type} — app types mentioned: react, react-native/mobile, backend/api;
   *   <li>{@code port} — the number after "port" ({@code create_app});
   *   <li>any other first parameter — the whole prompt (as before).
   * </ul>
   *
   * @throws MissingToolArgumentsException listing the required parameters that couldn't be filled
   */
  private void fillByParameterName(
      ObjectNode args, McpToolProvider provider, String toolName, String prompt) {
    java.util.List<ToolParameter> params =
        provider.toolDefinitions().stream()
            .filter(t -> t.name().equalsIgnoreCase(toolName))
            .findFirst()
            .map(ToolDefinition::parameters)
            .orElse(java.util.List.of());
    if (params.isEmpty()) {
      args.put("input", prompt);
      return;
    }
    String typed = ToolMatchText.of(prompt);
    if (typed.isEmpty()) typed = prompt;
    java.util.List<String> missing = new java.util.ArrayList<>();
    for (int i = 0; i < params.size(); i++) {
      ToolParameter param = params.get(i);
      String value =
          switch (param.name()) {
            case "location" -> extractLocation(prompt);
            case "ref" -> extractRef(typed);
            case "description" -> withoutRefs(typed);
            case "baseName" -> extractBaseName(typed);
            case "name" -> extractAppName(typed);
            case "type" -> extractAppType(typed);
            case "port" -> extractPort(typed);
            default -> i == 0 ? prompt : null;
          };
      if (value != null && !value.isBlank()) {
        args.put(param.name(), value);
      } else if (!param.optional()) {
        missing.add(param.name());
      }
    }
    if (!missing.isEmpty()) throw new MissingToolArgumentsException(toolName, missing);
  }

  /**
   * A git-agent reference, {@code repo:branch[:path]}: a repo name with a letter in it, a branch
   * starting with a letter or digit, an optional path. Not inside a URL or a path (the character
   * before must not be a word, dot, slash, colon or dash), so "10:30" and "http://h:8080" don't
   * count.
   */
  private static final Pattern REF =
      Pattern.compile(
          "(?<![\\w./:-])([A-Za-z0-9][A-Za-z0-9._-]*):([A-Za-z0-9][A-Za-z0-9._/-]*)"
              + "(?::([A-Za-z0-9._/@+-]+))?");

  /** The first git-agent reference in the text, trailing punctuation dropped; or {@code null}. */
  static String extractRef(String text) {
    Matcher m = REF.matcher(text);
    while (m.find()) {
      if (m.group(1).chars().anyMatch(Character::isLetter)) {
        return m.group().replaceAll("[.,;:)]+$", "");
      }
    }
    return null;
  }

  /** The text without its git-agent references, spaces tidied. */
  static String withoutRefs(String text) {
    String ref = extractRef(text);
    // The ref and a ":" or "," right after it ("fix spock:master:A.java: it fails").
    String rest = ref == null ? text : text.replaceFirst(Pattern.quote(ref) + "[:,]?", " ");
    return rest.replaceAll("[ \\t]{2,}", " ").replaceAll("^[\\s:,-]+|[\\s:,-]+$", "");
  }

  private static final Pattern BASE_NAME =
      Pattern.compile(
          "(?i)\\b(?:called|named|base ?name)\\s*[:=]?\\s*[\"'`]?([A-Za-z0-9][A-Za-z0-9._-]*)");

  /** The repo name after "called" / "named" / "baseName", or {@code null}. */
  static String extractBaseName(String text) {
    Matcher m = BASE_NAME.matcher(text);
    return m.find() ? m.group(1).replaceAll("[.]+$", "") : null;
  }

  private static final Pattern APP_REPO =
      Pattern.compile("(?i)\\b([A-Za-z0-9][A-Za-z0-9._-]*-(?:api|web|mobile))\\b");

  /**
   * The app {@code enhance_app} changes: the name after "called"/"named", else a repo name ending
   * in {@code -api}, {@code -web} or {@code -mobile}; or null.
   */
  static String extractAppName(String text) {
    String named = extractBaseName(text);
    if (named != null) {
      return named;
    }
    Matcher m = APP_REPO.matcher(text);
    return m.find() ? m.group(1) : null;
  }

  private static final Pattern PORT =
      Pattern.compile("(?i)\\bport\\s*(?:[:=]|of)?\\s*(\\d{4,5})\\b");

  /** The number after "port" ({@code create_app}'s backend port); or null. */
  static String extractPort(String text) {
    Matcher m = PORT.matcher(text);
    return m.find() ? m.group(1) : null;
  }

  private static final Pattern APP_TYPE =
      Pattern.compile("(?i)\\b(react[- ]?native|mobile|react|backend|api|server|spring)\\b");

  /** The app types the text mentions, in order, joined with "+" ({@code create_app}); or null. */
  static String extractAppType(String text) {
    java.util.LinkedHashSet<String> types = new java.util.LinkedHashSet<>();
    Matcher m = APP_TYPE.matcher(text);
    while (m.find()) {
      String word = m.group(1).toLowerCase(java.util.Locale.ROOT);
      types.add(
          word.startsWith("react") && word.length() > 5 || "mobile".equals(word)
              ? "react-native"
              : "react".equals(word) ? "react" : "backend");
    }
    return types.isEmpty() ? null : String.join("+", types);
  }
}
