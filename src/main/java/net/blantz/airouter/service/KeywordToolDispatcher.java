/*
 * Copyright (C) 2026 Brian Lantz
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later
 * version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY
 * WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
 * PARTICULAR PURPOSE. See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with
 * this program. If not, see <https://www.gnu.org/licenses/>.
 */
package net.blantz.airouter.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageType;
import dev.langchain4j.data.message.UserMessage;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import net.blantz.airouter.agents.FastAgent;
import net.blantz.airouter.memory.PendingToolCallStore;
import net.blantz.airouter.tools.ClusterToolDefinition;
import net.blantz.airouter.tools.MissingToolArgumentsException;
import net.blantz.mcp.api.ToolDefinition;
import net.blantz.mcp.api.ToolErrors;
import net.blantz.mcpserver.config.McpToolProvider;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Keyword MCP tool routing: detecting the tool a prompt names (directly or through the session's
 * previous user turn), building its arguments, holding tools that need confirmation until the next
 * turn says yes, and running the tool with its result narrated by FastAgent.
 *
 * <p>Detection ({@link #findTool}, {@link #findToolInContext}) is done once per request by {@link
 * RouteResolver} into the {@link RouteDecision}; execution is one policy, {@link #toolStep}, run
 * once per request by every route: {@code dispatch}'s alias and default routes, the {@code auto}
 * outcomes, every category route and streaming route. The one exception is a registry model that is
 * proxied to its backend (a real model name on a non-agent backend, see {@link
 * RegistryDispatcher}): it never runs keyword tools, so the client gets that model's own answer.
 *
 * <p>Scorer sessions are never tool-routed.
 */
@Component
public class KeywordToolDispatcher {

  private static final Logger log = LoggerFactory.getLogger(KeywordToolDispatcher.class);

  private static final String WEB_SEARCH = "web_search";
  private static final String QUERY = "query";

  /** Replies that only cancel a held tool: answered with a short note, not sent to a model. */
  private static final Set<String> NEGATIVE_REPLIES =
      Set.of(
          "no",
          "n",
          "nope",
          "nah",
          "no thanks",
          "no thank you",
          "cancel",
          "cancel it",
          "stop",
          "skip",
          "skip it",
          "abort",
          "don't",
          "dont",
          "do not",
          "never mind",
          "nevermind");

  private static final Set<String> AFFIRMATIVE_REPLIES =
      Set.of(
          "yes",
          "y",
          "yep",
          "yeah",
          "yea",
          "confirm",
          "confirmed",
          "proceed",
          "go ahead",
          "do it",
          "ok",
          "okay",
          "sure");

  /** The source of the router's own tools. */
  private static final String INTERNAL = "internal";

  private final McpToolProvider mcpTools;
  private final ToolCallSupport toolCalls;
  private final ObjectMapper objectMapper;
  private final FastAgent fastAgent;
  private final ConversationMemoryService memory;
  private final @Nullable PendingToolCallStore pendingToolCallStore;
  private final @Nullable ToolArgumentReader argumentReader;
  private final @Nullable UserPlace userPlace;

  /** What the user is asked when a request needs their place and none is known. */
  static final String WHERE_ARE_YOU =
      "Where are you? Tell me the place (a city is enough) and I'll use it for the rest of this"
          + " conversation.";

  /**
   * Creates the dispatcher.
   *
   * @param mcpTools the MCP tool catalogue
   * @param toolCalls tool-argument and tool-result helpers
   * @param objectMapper shared Jackson mapper
   * @param fastAgent narrates tool results
   * @param memory session memory (context matching, recording exchanges)
   * @param pendingToolCallStore holds tools awaiting confirmation, or {@code null} when none is
   *     configured (confirmation prompts are still sent, but a "yes" has nothing to run)
   */
  public KeywordToolDispatcher(
      final McpToolProvider mcpTools,
      final ToolCallSupport toolCalls,
      final ObjectMapper objectMapper,
      final FastAgent fastAgent,
      final ConversationMemoryService memory,
      @Nullable final PendingToolCallStore pendingToolCallStore) {
    this(mcpTools, toolCalls, objectMapper, fastAgent, memory, pendingToolCallStore, null);
  }

  /**
   * Creates the dispatcher with a model to read a tool's arguments from a request the patterns
   * can't be relied on for (Ai-router#50).
   *
   * @param mcpTools the tool catalog
   * @param toolCalls the argument patterns and the narration prompt
   * @param objectMapper builds the argument objects
   * @param fastAgent narrates tool results
   * @param memory the conversation memory
   * @param pendingToolCallStore where a call waits for the user's "yes"; may be {@code null}
   * @param argumentReader reads arguments with the fast model; {@code null}: patterns only
   */
  public KeywordToolDispatcher(
      final McpToolProvider mcpTools,
      final ToolCallSupport toolCalls,
      final ObjectMapper objectMapper,
      final FastAgent fastAgent,
      final ConversationMemoryService memory,
      @Nullable final PendingToolCallStore pendingToolCallStore,
      @Nullable final ToolArgumentReader argumentReader) {
    this(
        mcpTools,
        toolCalls,
        objectMapper,
        fastAgent,
        memory,
        pendingToolCallStore,
        argumentReader,
        null);
  }

  /**
   * Creates the dispatcher that also knows where the user is, for a request that needs a place and
   * names none (Ai-router#51).
   *
   * @param mcpTools the tool catalog
   * @param toolCalls the argument patterns and the narration prompt
   * @param objectMapper builds the argument objects
   * @param fastAgent narrates tool results
   * @param memory the conversation memory
   * @param pendingToolCallStore where a call waits for the user's "yes"; may be {@code null}
   * @param argumentReader reads arguments with the fast model; {@code null}: patterns only
   * @param userPlace the user's place; {@code null}: a request without a place is left as it was
   */
  @org.springframework.beans.factory.annotation.Autowired
  public KeywordToolDispatcher(
      final McpToolProvider mcpTools,
      final ToolCallSupport toolCalls,
      final ObjectMapper objectMapper,
      final FastAgent fastAgent,
      final ConversationMemoryService memory,
      @Nullable final PendingToolCallStore pendingToolCallStore,
      @Nullable final ToolArgumentReader argumentReader,
      @Nullable final UserPlace userPlace) {
    this.argumentReader = argumentReader;
    this.userPlace = userPlace;
    this.mcpTools = mcpTools;
    this.toolCalls = toolCalls;
    this.objectMapper = objectMapper;
    this.fastAgent = fastAgent;
    this.memory = memory;
    this.pendingToolCallStore = pendingToolCallStore;
  }

  // ── Detection (used by RouteResolver) ─────────────────────────────────────

  /**
   * Returns the MCP tool the prompt names by keyword. Only the typed words count: fenced code
   * blocks (attached files) are left out ({@link ToolMatchText}).
   *
   * @param prompt the user prompt
   * @return the tool name, or {@code null}
   */
  public @Nullable String findTool(final String prompt) {
    final String text = ToolMatchText.of(prompt);
    return text.isEmpty() ? null : mcpTools.findMcpTool(text);
  }

  /**
   * Tries to match an MCP tool using conversation context when the bare prompt has no tool
   * keywords. Prepends the most recent user turn from session history to the current prompt and
   * re-runs tool detection — covers follow-up questions like "what about in Tampa?" after a prior
   * weather exchange. Logs nothing: the match is logged when a route acts on it.
   *
   * @param prompt the user prompt
   * @param sid the session id
   * @return the tool name, or {@code null}
   */
  public @Nullable String findToolInContext(final String prompt, final String sid) {
    final String text = ToolMatchText.of(prompt);
    if (text.isEmpty()) return null;
    final List<ChatMessage> history = memory.history(sid);
    for (int i = history.size() - 1; i >= 0; i--) {
      final ChatMessage msg = history.get(i);
      if (msg.type() == ChatMessageType.USER) {
        return mcpTools.findMcpTool(
            ToolMatchText.of(((UserMessage) msg).singleText()) + "\n" + text);
      }
    }
    return null;
  }

  /**
   * Whether the prompt answers a call pending confirmation for the session with a bare "yes" (runs
   * it) or a bare "no" (cancels it with a short note). Either way the tool step answers it, so a
   * streaming request goes through the fast route instead of the live stream. Does not consume the
   * call.
   *
   * @param prompt the user prompt
   * @param sid the session id
   * @return {@code true} when the reply runs or cancels a held tool
   */
  public boolean isConfirmationReply(final String prompt, final String sid) {
    return answersWhere(prompt, sid)
        || (pendingToolCallStore != null
            && pendingToolCallStore.hasPending(sid)
            && (isAffirmativeReply(prompt) || isNegativeReply(prompt)));
  }

  // Whether the reply answers "where are you?" for this session: a place, or a bare "no".
  private boolean answersWhere(final String prompt, final String sid) {
    return userPlace != null
        && userPlace.asked(sid)
        && (isNegativeReply(prompt) || UserPlace.placeIn(prompt).isPresent());
  }

  // ── Execution ─────────────────────────────────────────────────────────────

  /**
   * The keyword-tool step every route runs once per request, before any agent: answers the prompt
   * when it confirms a pending tool call or names an MCP tool (directly, or else through the
   * session's previous user turn), recording the exchange to memory. Skipped for scorer sessions
   * and for a decision whose step already ran ({@link RouteDecision#toolStepDone()}) — so a failed
   * tool is never retried later in the same request, and a pending call is consumed only once.
   *
   * @param decision the request's route decision
   * @param sid the session id
   * @param prompt the user prompt
   * @return the answer, or empty to continue to the agent (mark the decision {@link
   *     RouteDecision#afterToolStep()} before routing on)
   */
  public Optional<String> toolStep(
      final RouteDecision decision, final String sid, final String prompt) {
    if (decision.isScorer() || decision.toolStepDone()) return Optional.empty();
    final Optional<String> placed = resolvePlaceAnswer(prompt, sid);
    if (placed.isPresent()) {
      memory.recordToMemory(prompt, placed.get(), sid);
      return placed;
    }
    final boolean hadPending = pendingToolCallStore != null && pendingToolCallStore.hasPending(sid);
    final Optional<String> confirmed = resolvePendingConfirmation(prompt, sid);
    if (confirmed.isPresent()) {
      memory.recordToMemory(prompt, confirmed.get(), sid);
      return confirmed;
    }
    String toolName = decision.directTool();
    // A reply that just cancelled a held tool ("no") must not match that tool again through the
    // previous user turn; a reply that itself names a tool still matches directly.
    if (toolName == null && decision.contextTool() != null && !hadPending) {
      toolName = decision.contextTool();
      log.info(
          "Dispatch: MCP tool='{}' matched via context (prior user turn) session={}",
          toolName,
          sid);
    }
    if (toolName != null) {
      final Optional<String> toolResult = dispatchMcpTool(toolName, decision, sid);
      if (toolResult.isPresent()) {
        memory.recordToMemory(prompt, toolResult.get(), sid);
        return toolResult;
      }
    }
    return Optional.empty();
  }

  // ── Steps ─────────────────────────────────────────────────────────────────

  /**
   * Builds the tool's arguments and runs it — or holds it for confirmation, or asks for missing
   * arguments.
   *
   * @return the answer, or empty when the tool failed (the caller continues routing)
   */
  Optional<String> dispatchMcpTool(
      final String toolName, final RouteDecision decision, final String sid) {
    log.info("Dispatch: MCP tool='{}' session={}", toolName, sid);
    // A web search for a follow-up ("who is famous for completing it?") searches with the
    // question it refers back to; other tools read their arguments from the prompt alone.
    final String argsText =
        WEB_SEARCH.equals(toolName) ? decision.routingText() : decision.prompt();
    final boolean confirm = requiresConfirmation(toolName);
    // A tool that takes a place: when the request names none, the user's own is meant (#51).
    final String placeParameter = confirm ? null : placeParameter(toolName);
    final boolean byPatterns =
        ToolCallSupport.plain(argsText)
            && (placeParameter == null || ToolCallSupport.namesPlace(argsText));
    ObjectNode args;
    try {
      args = toolCalls.buildToolArguments(objectMapper, mcpTools, toolName, argsText);
      // The patterns always produce something. For a request that is more than a plain line, what
      // they cut out is a guess, so a tool about to run unasked gets its arguments from a model;
      // when the model finds none in the text either, the tool isn't run on the guess and the
      // request goes on to normal routing.
      if (!confirm && !byPatterns && readable(toolName)) {
        final Optional<ObjectNode> read = readByModel(toolName, argsText, placeParameter);
        if (read.isEmpty()) {
          log.info(
              "Dispatch: MCP tool='{}' not run, no arguments found in a long request session={}",
              toolName,
              sid);
          return Optional.empty();
        }
        args = read.get();
      }
    } catch (MissingToolArgumentsException e) {
      final Optional<ObjectNode> read = readByModel(toolName, argsText, placeParameter);
      if (read.isPresent()) {
        args = read.get();
      } else {
        log.info(
            "Dispatch: MCP tool='{}' missing required params {} session={}",
            toolName,
            e.missingParameters(),
            sid);
        return Optional.of(
            "This looks like a request to use the '"
                + toolName
                + "' tool, but I'm missing required information: "
                + String.join(", ", e.missingParameters())
                + ". Please include those details and I'll try again.");
      }
    }

    if (confirm) {
      if (pendingToolCallStore != null) {
        pendingToolCallStore.put(sid, toolName, args);
      }
      log.info("Dispatch: MCP tool='{}' held for confirmation session={}", toolName, sid);
      return Optional.of(
          "I found a match for the '"
              + toolName
              + "' tool with these arguments:\n\n"
              + args.toPrettyString()
              + "\n\nReply \"yes\" to run it, or anything else to cancel.");
    }

    String usedPlace = null;
    final UserPlace where = userPlace;
    if (where != null) {
      final Optional<String> place = where.of(sid);
      if (WEB_SEARCH.equals(toolName) && place.isPresent() && args.path(QUERY).isTextual()) {
        args.put(QUERY, UserPlace.nearMe(args.path(QUERY).asText(), place.get()));
      }
      if (placeParameter != null && UserPlace.meansTheUser(args.path(placeParameter).asText(""))) {
        if (place.isEmpty()) {
          where.ask(sid, toolName, args, placeParameter, decision.prompt());
          log.info("Dispatch: MCP tool='{}' waits for the user's place session={}", toolName, sid);
          return Optional.of(WHERE_ARE_YOU);
        }
        usedPlace = place.get();
        args.put(placeParameter, usedPlace);
      }
    }

    try {
      final String answer = executeMcpTool(toolName, args, sid, decision.prompt(), true);
      return Optional.of(usedPlace == null ? answer : answer + placeNote(usedPlace));
    } catch (Exception e) {
      log.error("Dispatch: MCP tool='{}' failed: {}", toolName, e.getMessage(), e);
      return Optional.empty(); // fall through to normal routing
    }
  }

  /**
   * Calls the tool and turns its result into a response string — narrated by FastAgent unless it's
   * an image result, in which case a Markdown image tag pointing at the served URL is returned
   * directly so the client renders it inline (Spock's message renderer already runs Markdown
   * through {@code marked}/DOMPurify, so no client-side changes are needed for this). Shared by the
   * immediate-execute path in {@link #dispatchMcpTool} and the confirmed-later-execute path in
   * {@link #resolvePendingConfirmation}.
   *
   * @param question the user's prompt, given to the narrating model so it answers that question;
   *     {@code null} on the confirm-later path, where the current prompt is just "yes"
   */
  private String executeMcpTool(
      final String toolName,
      final ObjectNode args,
      final String sid,
      final @Nullable String question,
      final boolean failOnError)
      throws Exception {
    net.blantz.airouter.feedback.RequestTrace.tool(toolName);
    final var result = mcpTools.dispatchToolCall(toolName, args, sid);
    // A tool that reports a failure on arguments it was never asked for by name (a location the
    // patterns cut wrong, say) is no answer: the request goes on to normal routing, where the
    // model can make the call itself. A call the user confirmed shows its failure as it is.
    final boolean failed = ToolErrors.takeError(result);
    final String toolText = toolCalls.extractTextFromToolResult(result);
    if (failed && failOnError) throw new IllegalStateException(toolText);
    if (toolText.contains("Image generated successfully")) {
      String url = "";
      // The caption (Ai-router#6) is the image's alt text, for screen readers and Spock's <img
      // alt>.
      String alt = "Generated image";
      for (final String line : toolText.split("\n")) {
        if (line.startsWith("URL:") && url.isEmpty()) url = line.substring(4).strip();
        if (line.startsWith("Caption:")) alt = line.substring(8).strip();
      }
      return url.isBlank() ? toolText : "![" + alt + "](" + url + ")\n\nDownload: " + url;
    }
    // Tool call succeeded — narrate the result; if narration fails, return raw tool text.
    log.info(
        "Dispatch: MCP tool='{}' narrating result ({} chars) session={}",
        toolName,
        toolText.length(),
        sid);
    final String narration = ToolCallSupport.narrationPrompt(question, toolText);
    try {
      return fastAgent.chat(sid, narration);
    } catch (Exception narrationEx) {
      log.warn(
          "Dispatch: MCP tool='{}' narration failed — returning raw result: {}",
          toolName,
          narrationEx.getMessage());
      return toolText;
    }
  }

  // The arguments as the fast model reads them, for a tool that isn't the router's own: the
  // router's tools (image, web search, page fetch) take the request as it is and read it
  // themselves.
  private Optional<ObjectNode> readByModel(
      final String toolName, final String text, final @Nullable String spare) {
    final ToolArgumentReader reader = argumentReader;
    if (reader == null) return Optional.empty();
    return readableTool(toolName).flatMap(t -> reader.read(t, text, spare));
  }

  // The parameter a place goes in, for a tool whose arguments a model reads; null when the tool
  // takes no place or the user's place isn't kept here.
  private @Nullable String placeParameter(final String toolName) {
    if (userPlace == null) return null;
    return readableTool(toolName).flatMap(UserPlace::parameter).orElse(null);
  }

  // Said under an answer for a place the user didn't name, so a wrong one is seen at once.
  private static String placeNote(final String place) {
    return "\n\n(Place used: " + place + ".)";
  }

  /**
   * Answers a reply to "where are you?": the held tool runs for the place, which is then kept for
   * the session. The held call is consumed either way.
   *
   * @return the tool's answer, a short note for a bare "no"; empty when nothing was held, the reply
   *     names no place, or the tool fails for it (the reply is then a message of its own)
   */
  Optional<String> resolvePlaceAnswer(final String prompt, final String sid) {
    final UserPlace where = userPlace;
    if (where == null) return Optional.empty();
    final Optional<UserPlace.Asked> held = where.take(sid);
    if (held.isEmpty()) return Optional.empty();
    final UserPlace.Asked call = held.get();
    if (isNegativeReply(prompt)) return Optional.of("OK, I won't look that up.");
    final Optional<String> place = UserPlace.placeIn(prompt);
    if (place.isEmpty()) return Optional.empty();
    final ObjectNode args = call.args().deepCopy().put(call.parameter(), place.get());
    try {
      final String answer = executeMcpTool(call.tool(), args, sid, call.question(), true);
      where.remember(sid, place.get());
      log.info("Dispatch: MCP tool='{}' ran for the user's place session={}", call.tool(), sid);
      return Optional.of(answer);
    } catch (Exception e) {
      log.info(
          "Dispatch: MCP tool='{}' failed for the place given: {} session={}",
          call.tool(),
          e.getMessage(),
          sid);
      return Optional.empty();
    }
  }

  // Whether a model reads this tool's arguments: there is a reader, and the tool is not the
  // router's own.
  private boolean readable(final String toolName) {
    return readableTool(toolName).isPresent();
  }

  private Optional<? extends ToolDefinition> readableTool(final String toolName) {
    if (argumentReader == null) return Optional.empty();
    return mcpTools.toolDefinitions().stream()
        .filter(t -> t.name().equalsIgnoreCase(toolName))
        .findFirst()
        .filter(t -> !INTERNAL.equals(t.source()));
  }

  /**
   * Returns {@code true} if the named tool is a {@link ClusterToolDefinition} with {@link
   * ClusterToolDefinition#requiresConfirmation()} set. Unknown tools (not found, or not a {@code
   * ClusterToolDefinition}) default to {@code false} — this only ever tightens behavior for tools
   * the assembled catalog actually flagged.
   */
  private boolean requiresConfirmation(final String toolName) {
    return mcpTools.toolDefinitions().stream()
        .filter(t -> t.name().equalsIgnoreCase(toolName))
        .findFirst()
        .filter(ClusterToolDefinition.class::isInstance)
        .map(ClusterToolDefinition.class::cast)
        .map(ClusterToolDefinition::requiresConfirmation)
        .orElse(false);
  }

  /**
   * Resolves a pending MCP tool call awaiting confirmation for this session, if one exists. The
   * pending call is consumed either way: a reply other than "yes" cancels it.
   *
   * <p>Used only by the auto-execute keyword-dispatch path — clients with their own tool-approval
   * step (Claude Code's streaming synthetic {@code tool_use} path) never reach {@link
   * #dispatchMcpTool}, so they never accumulate a pending call here.
   *
   * @return the tool's answer when a pending call was confirmed, a short "cancelled" note when the
   *     reply was a bare "no"; empty otherwise, in which case the caller should continue handling
   *     {@code prompt} as a fresh message
   */
  Optional<String> resolvePendingConfirmation(final String prompt, final String sid) {
    if (pendingToolCallStore == null) return Optional.empty();
    final Optional<PendingToolCallStore.PendingCall> pending = pendingToolCallStore.consume(sid);
    if (pending.isEmpty()) return Optional.empty();
    final PendingToolCallStore.PendingCall call = pending.get();
    if (!isAffirmativeReply(prompt)) {
      log.info("Dispatch: pending MCP tool='{}' cancelled session={}", call.toolName(), sid);
      return isNegativeReply(prompt)
          ? Optional.of("OK, cancelled — I won't run '" + call.toolName() + "'.")
          : Optional.empty();
    }
    log.info("Dispatch: pending MCP tool='{}' confirmed session={}", call.toolName(), sid);
    try {
      return Optional.of(executeMcpTool(call.toolName(), call.args(), sid, null, false));
    } catch (Exception e) {
      log.error("Dispatch: confirmed MCP tool='{}' failed: {}", call.toolName(), e.getMessage(), e);
      return Optional.of("Sorry, running '" + call.toolName() + "' failed: " + e.getMessage());
    }
  }

  /**
   * Whether a reply confirms a held tool ("yes", "ok", "go ahead", … ignoring case, surrounding
   * space and trailing {@code .}/{@code !}).
   *
   * @param prompt the reply
   * @return {@code true} for an affirmative reply
   */
  static boolean isAffirmativeReply(final String prompt) {
    return AFFIRMATIVE_REPLIES.contains(normalizeReply(prompt));
  }

  /**
   * Whether a reply only cancels a held tool ("no", "cancel", "never mind", … ignoring case,
   * surrounding space, trailing {@code .}/{@code !} and a curly apostrophe).
   *
   * @param prompt the reply
   * @return {@code true} for a bare negative reply
   */
  static boolean isNegativeReply(final String prompt) {
    return NEGATIVE_REPLIES.contains(normalizeReply(prompt));
  }

  private static String normalizeReply(final String prompt) {
    if (prompt == null) return "";
    return prompt
        .strip()
        .toLowerCase(Locale.ROOT)
        .replace('\u2019', '\'')
        .replaceAll("[.!]+$", "")
        .strip();
  }
}
