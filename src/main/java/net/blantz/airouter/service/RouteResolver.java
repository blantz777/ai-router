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

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import net.blantz.airouter.classifier.FollowUp;
import net.blantz.airouter.classifier.PromptClassifier;
import net.blantz.airouter.classifier.SemanticRouter;
import net.blantz.airouter.rag.RagProbe;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Builds the {@link RouteDecision} for a request: the short-alias lookup, the follow-up-aware
 * routing and search text, the MCP tool the prompt names, and — on demand — the {@code auto}
 * classification (the {@link PromptClassifier} plus the {@link RagProbe}).
 *
 * <h2>Sharing a decision across the {@code ClusterService} calls</h2>
 *
 * {@code dispatch} resolves once and threads the decision through every step. A streaming chat
 * ({@code ClusterService.chat}) makes two calls for one request: {@code resolveStreamingCategory}
 * (which classifies {@code auto}) and then {@code streamByCategory} or {@code routeByCategory}. A
 * classified {@code auto} decision made for a session is therefore remembered under (session,
 * prompt) and taken — removed — by the next {@link #decisionFor} for the same pair, so the second
 * call neither re-classifies nor re-reads memory. An entry nobody takes (the live fast stream needs
 * no second call) expires after {@link #CACHE_TTL_MS}, and {@link #forget} drops a session's
 * entries when its memory changes. Sessionless resolves are not remembered: the following call
 * carries a session id the decision didn't see, so it resolves afresh with that session's memory;
 * the classifier and probe still ran only once.
 *
 * <h2>Keyword or semantic classification</h2>
 *
 * With {@code cluster.routing.classifier=semantic} a {@link SemanticRouter} is wired in: it decides
 * the {@code auto} route (falling back to the {@link PromptClassifier} when unsure) and combines
 * its tool routes with the keyword tool match. Without it (the {@code keyword} setting) routing is
 * the {@link PromptClassifier} and the keyword tool predicates alone.
 */
@Component
public class RouteResolver {

  private static final Logger log = LoggerFactory.getLogger(RouteResolver.class);

  /**
   * Static role-alias map. These are the only hard-coded model name mappings in the system. Every
   * other model name is resolved dynamically by {@link
   * net.blantz.airouter.registry.BackendRegistry}. Claude Code model names ({@code
   * claude-sonnet-4-6}, etc.) are intentionally absent — they fall through to FastAgent.
   */
  public static final Map<String, Role> SHORT_ALIASES =
      Map.ofEntries(
          Map.entry("planner", Role.PLAN),
          Map.entry("coder", Role.CODE),
          Map.entry("critic", Role.REVIEW),
          Map.entry("review", Role.REVIEW),
          Map.entry("rag", Role.RAG),
          Map.entry("documents", Role.RAG),
          Map.entry("brainiac", Role.STRONG),
          Map.entry("fast", Role.FAST),
          Map.entry("vision", Role.VISION),
          Map.entry(AppleRouteHandler.ALIAS, Role.APPLE),
          Map.entry(AppleRouteHandler.ADVANCED_ALIAS, Role.APPLE),
          Map.entry("groq", Role.GROQ),
          Map.entry("gemini", Role.GEMINI),
          Map.entry("openrouter", Role.OPENROUTER),
          Map.entry("anthropic", Role.ANTHROPIC),
          Map.entry("fusion", Role.FUSION),
          Map.entry("auto", Role.AUTO));

  /** How long a remembered streaming decision waits for the call that uses it. */
  static final long CACHE_TTL_MS = 30_000;

  private record Remembered(RouteDecision decision, long at) {}

  private final PromptClassifier promptClassifier;
  private final @Nullable RagProbe ragProbe;
  private final ConversationMemoryService memory;
  private final KeywordToolDispatcher tools;
  private final @Nullable SemanticRouter semantic;
  private final Map<String, Remembered> remembered = new ConcurrentHashMap<>();
  private LongSupplier clock = System::currentTimeMillis;
  private SearchRewriter rewriter;

  /**
   * Creates the resolver.
   *
   * @param promptClassifier heuristic classifier for {@code auto}
   * @param ragProbe resolves the classifier's {@code probe}, or {@code null} (then {@code probe}
   *     means fast)
   * @param memory session memory, for the follow-up-aware texts
   * @param tools MCP tool detection
   */
  public RouteResolver(
      final PromptClassifier promptClassifier,
      @Nullable final RagProbe ragProbe,
      final ConversationMemoryService memory,
      final KeywordToolDispatcher tools) {
    this(promptClassifier, ragProbe, memory, tools, null);
  }

  /**
   * Creates the resolver, with the semantic router when {@code
   * cluster.routing.classifier=semantic}.
   *
   * @param promptClassifier heuristic classifier for {@code auto} (the semantic router's fallback)
   * @param ragProbe resolves the classifier's {@code probe}, or {@code null} (then {@code probe}
   *     means fast)
   * @param memory session memory, for the follow-up-aware texts
   * @param tools MCP tool detection
   * @param semantic the semantic router, or {@code null} for keyword routing
   */
  @Autowired
  public RouteResolver(
      final PromptClassifier promptClassifier,
      @Nullable final RagProbe ragProbe,
      final ConversationMemoryService memory,
      final KeywordToolDispatcher tools,
      @Nullable final SemanticRouter semantic) {
    this.promptClassifier = promptClassifier;
    this.ragProbe = ragProbe;
    this.memory = memory;
    this.tools = tools;
    this.semantic = semantic;
  }

  /**
   * Adds the second search lane ({@code cluster.routing.condense.enabled=true}).
   *
   * @param rewriter the rewriter
   */
  @Autowired(required = false)
  void setSearchRewriter(final SearchRewriter rewriter) {
    this.rewriter = rewriter;
  }

  /**
   * Returns the short alias a model hint names, ignoring case.
   *
   * @param modelHint the model name from the request (may be {@code null})
   * @return the alias's role, or {@code null}
   */
  public static @Nullable Role aliasRole(final @Nullable String modelHint) {
    return modelHint == null ? null : SHORT_ALIASES.get(modelHint.toLowerCase(Locale.ROOT));
  }

  /**
   * Resolves a request without classifying it: alias, routing and search text, tool matches.
   *
   * @param prompt the user prompt
   * @param modelHint the model name from the request (may be {@code null})
   * @param sessionId the session id (may be {@code null}: no memory, no context tool match)
   * @return the decision; {@link RouteDecision#category} is set for a non-{@code auto} alias
   */
  public RouteDecision resolve(
      final String prompt, final @Nullable String modelHint, final String sessionId) {
    final Role role = aliasRole(modelHint);
    // Route on what the user typed: an attached file (a fenced block) would otherwise decide the
    // route — a README makes "add a line to this file" look like a knowledge-base question.
    final String typed = typedText(prompt);
    final PromptClassifier.Decision promptVerdict = promptClassifier.decide(typed);
    final String routingText = memory.routingText(typed, sessionId, promptVerdict.fallback());
    // The documents' names for what the prompt names ("Java 28" → also "JDK 28").
    final String searchText =
        Objects.requireNonNull(
            net.blantz.airouter.classifier.SearchAliases.expand(
                memory.searchText(typed, sessionId, routingText)),
            "text in, text out");
    final boolean scorer = sessionId != null && sessionId.endsWith(RouteDecision.SCORER_SUFFIX);
    String directTool = null;
    String contextTool = null;
    boolean confirmationReply = false;
    java.time.Instant recentSince = null;
    if (!scorer) {
      directTool = tools.findTool(prompt);
      boolean notATool = false;
      if (semantic != null) {
        final SemanticRouter.ToolChoice choice =
            semantic.tool(ToolMatchText.of(prompt), directTool);
        directTool = choice.tool();
        notATool = choice.confidentNonTool();
      }
      recentSince = recentNewsSince(typed, searchText, role, directTool);
      // A news question answered from recent items: no context tool either (recentNews below
      // drops the web search).
      notATool |= recentSince != null;
      if (sessionId != null) {
        if (directTool == null && !notATool) {
          contextTool = tools.findToolInContext(prompt, sessionId);
        }
        confirmationReply = tools.isConfirmationReply(prompt, sessionId);
      }
    }
    final String category = role == null || role == Role.AUTO ? null : role.key();
    final RouteDecision resolved =
        new RouteDecision(
            prompt,
            sessionId,
            modelHint,
            role,
            routingText,
            searchText,
            promptVerdict,
            directTool,
            contextTool,
            confirmationReply,
            category,
            null,
            false);
    final RouteDecision decision =
        recentSince == null ? resolved : resolved.recentNews(recentSince);
    if (rewriter != null
        && sessionId != null
        && !scorer
        && decision.directTool() == null
        && decision.contextTool() == null
        && !confirmationReply
        && (role == null || SEARCHING_ROLES.contains(role))) {
      // Not started yet: only a probe or a retriever starts it, so the live fast stream and the
      // tool routes never call the model.
      return logged(decision.withRewrite(rewriter.rewrite(typed, memory.history(sessionId))));
    }
    return logged(decision);
  }

  /**
   * For an {@code auto} news question that matched {@code web_search} on its time words ("this
   * week's Java news"), the earliest publish time to answer it from when the knowledge base holds
   * recent items close to it (Ai-router#31): ingest-watcher's feeds bring in the InfoQ and Baeldung
   * Java news as it is published, newer than a web search's top five. Not for a prompt that asks
   * for the web outright, names no news or recent time ("the current price of gold"), or whose
   * recent items don't match ({@link RagProbe#hasRecentDocuments}): those keep their web search.
   *
   * @return the earliest publish time, or {@code null} to keep the web search
   */
  private java.time.@Nullable Instant recentNewsSince(
      final String typed,
      final String searchText,
      final @Nullable Role role,
      final @Nullable String directTool) {
    if (ragProbe == null
        || role != Role.AUTO
        || !WEB_SEARCH.equals(directTool)
        || net.blantz.airouter.tools.WebSearchTool.asksForTheWeb(typed)) return null;
    final java.time.Instant since =
        net.blantz.airouter.classifier.RecentWindow.of(typed)
            .map(window -> java.time.Instant.now().minus(window))
            .orElse(null);
    final boolean answer = since != null && ragProbe.hasRecentDocuments(searchText, since);
    if (answer) {
      log.info("Route: a news question with recent items since {} → rag, not web_search", since);
    }
    return answer ? since : null;
  }

  private static final String WEB_SEARCH = "web_search";

  /** Aliases whose route may search the knowledge base (no alias, {@code null}, may too). */
  private static final java.util.Set<Role> SEARCHING_ROLES =
      java.util.EnumSet.of(Role.AUTO, Role.RAG, Role.STRONG, Role.PLAN);

  private static RouteDecision logged(final RouteDecision decision) {
    log.debug(
        "Route: resolved hint='{}' role={} joined={} tool={} contextTool={} confirmation={}"
            + " session={}",
        decision.modelHint(),
        decision.role(),
        decision.isJoined(),
        decision.directTool(),
        decision.contextTool(),
        decision.confirmationReply(),
        decision.sessionId());
    return decision;
  }

  /**
   * Returns the decision with its {@code auto} classification, running the classifier and the RAG
   * probe at most once per decision. The classifier's {@code probe} (a factual question) becomes
   * {@code rag} when the knowledge base has a close match and {@code fast} otherwise; a follow-up
   * that matches no signal even with its previous question is probed too, going to {@code rag} on a
   * match and staying on the {@code brainiac} default otherwise.
   *
   * @param decision a resolved decision
   * @return the classified decision ({@code decision} itself when already classified)
   */
  public RouteDecision classified(final RouteDecision decision) {
    if (decision.isClassified()) return decision;
    final boolean joined = decision.isJoined();
    if (joined) {
      log.info(
          "Dispatch: follow-up — routing with the previous question session={}",
          decision.sessionId());
    }
    PromptClassifier.Decision keywordVerdict =
        joined ? promptClassifier.decide(decision.routingText()) : decision.promptVerdict();
    if (joined && keywordVerdict.fallback()) {
      keywordVerdict = previousRoute(decision, keywordVerdict);
    }
    final PromptClassifier.Decision verdict =
        semantic == null
            ? promptClassifier.announce(keywordVerdict)
            : semantic.decide(decision.routingText(), keywordVerdict);
    final String search =
        joined
            ? decision.searchText()
            : Objects.requireNonNull(
                net.blantz.airouter.classifier.SearchAliases.expand(typedText(decision.prompt())),
                "text in, text out");
    String category = verdict.category();
    if (SEARCHING_CATEGORIES.contains(category)) {
      // In parallel with the probe: the rewrite is ready, or nearly, when the probe or the
      // retriever wants it.
      decision.rewrite().begin();
    }
    if ("probe".equals(category)) {
      category = probe(search, decision) ? "rag" : "fast";
    } else if (joined && "brainiac".equals(category) && verdict.fallback()) {
      // A follow-up that matches no signal even with its previous question ("provide me a more
      // detailed contents of the course") would only reach brainiac by default; when the knowledge
      // base covers it, RAG answers in seconds instead of a web-searching brainiac in a minute.
      category = probe(search, decision) ? "rag" : "brainiac";
    }
    return decision.classifiedAs(category, verdict);
  }

  /** A follow-up this short asks the same kind of thing its previous question did. */
  static final int SHORT_FOLLOW_UP_WORDS = 6;

  /**
   * The keyword route for a short follow-up whose joined text matched no signal: the route its
   * previous question gets on its own. "How about Python?" after "Is Java fast?" joined to 31
   * characters, past the short-question rule, and fell to the brainiac default (52 s); the previous
   * question alone is a short question, so the follow-up probes and goes to fast like it. A longer
   * follow-up, or a previous question that matched nothing either, keeps the default.
   */
  private PromptClassifier.Decision previousRoute(
      final RouteDecision decision, final PromptClassifier.Decision fallback) {
    final String typed = typedText(decision.prompt());
    final String joined = decision.routingText();
    if (typed.split("\\s+").length >= SHORT_FOLLOW_UP_WORDS || !joined.endsWith("\n" + typed)) {
      return fallback;
    }
    final String previous = joined.substring(0, joined.length() - typed.length() - 1);
    final PromptClassifier.Decision before = promptClassifier.decide(previous);
    return before.fallback()
        ? fallback
        : new PromptClassifier.Decision(
            before.category(),
            "short follow-up, as its previous question: " + before.reason(),
            false);
  }

  /**
   * The prompt without fenced code blocks (the whole prompt when it is only code), and without a
   * request to speak the answer ({@link net.blantz.airouter.classifier.SpokenAsk}).
   */
  static String typedText(final String prompt) {
    final String typed = ToolMatchText.of(prompt);
    // "… And speak the response" asks Spock to read the answer aloud; it isn't part of the
    // question.
    return net.blantz.airouter.classifier.SpokenAsk.strip(typed.isEmpty() ? prompt : typed);
  }

  /** Classifier routes whose agents search the knowledge base. */
  private static final java.util.Set<String> SEARCHING_CATEGORIES =
      java.util.Set.of("probe", "rag", "brainiac", "plan");

  /**
   * Whether the knowledge base has a close match for the rules' search text or, failing that, for
   * the rewrite: the rules still decide that this is a factual question; the rewrite only gets a
   * second look at the knowledge base ("And what about 27?" names nothing the probe can find).
   */
  private boolean probe(final String text, final RouteDecision decision) {
    if (ragProbe == null) return false;
    if (ragProbe.hasRelevantDocuments(text)) return true;
    final String second = decision.searchRewrite();
    return second != null && ragProbe.hasRelevantDocuments(second);
  }

  /**
   * Returns the specialist routing category for a model hint, or {@code null} if the hint should
   * fall through to FastAgent: {@code "auto"} (classified at dispatch time), {@code "fast"}, and
   * any unrecognised model name — including Claude model names used by Claude Code for
   * self-identification.
   *
   * @param modelHint the model name from the request (may be {@code null})
   * @return a specialist category, or {@code null} for the fast path
   */
  public @Nullable String specialistCategory(final @Nullable String modelHint) {
    final Role role = aliasRole(modelHint);
    if (role == null || role == Role.FAST || role == Role.AUTO) return null;
    return role.key();
  }

  /**
   * Resolves the route for a streaming request. {@code auto} is classified (and, with a session,
   * remembered for the call that runs the route): a {@code fast} result returns {@code null} so the
   * caller streams live from the fast model, anything else names the specialist to run. Every other
   * hint resolves as {@link #specialistCategory}. With a session, a follow-up is classified and
   * probed together with the question it refers back to (see {@link FollowUp}).
   *
   * @param modelHint the model name from the request (may be {@code null})
   * @param prompt the user prompt
   * @param sessionId the session id (may be {@code null})
   * @return the specialist category, or {@code null} for the live fast stream
   */
  public @Nullable String streamingCategory(
      final @Nullable String modelHint, final String prompt, final String sessionId) {
    if (aliasRole(modelHint) != Role.AUTO) return specialistCategory(modelHint);
    final RouteDecision decision = classified(resolve(prompt, modelHint, sessionId));
    remember(decision);
    log.info("Dispatch: streaming auto → classifier='{}'", decision.category());
    return "fast".equals(decision.category()) ? null : decision.category();
  }

  /**
   * Returns the decision for a category route: the one {@link #streamingCategory} just made for
   * this session and prompt, if it is still fresh, else a new (unclassified) resolve.
   *
   * @param sessionId the session id
   * @param prompt the user prompt
   * @return the decision
   */
  public RouteDecision decisionFor(final String sessionId, final String prompt) {
    if (sessionId != null) {
      final Remembered entry = remembered.remove(key(sessionId, prompt));
      if (entry != null && !isExpired(entry, clock.getAsLong())) {
        log.debug("Route: reusing the streaming decision session={}", sessionId);
        return entry.decision();
      }
    }
    return resolve(prompt, null, sessionId);
  }

  /**
   * Drops the decisions remembered for a session, whose memory just changed.
   *
   * @param sessionId the session id (no-op when {@code null})
   */
  public void forget(final String sessionId) {
    if (sessionId == null) return;
    final String prefix = sessionId + '\u0000';
    remembered.keySet().removeIf(k -> k.startsWith(prefix));
  }

  /** Replaces the millisecond clock the remembered decisions expire by (for tests). */
  void useClock(final LongSupplier millis) {
    this.clock = millis;
  }

  /** Number of remembered decisions (for tests). */
  int rememberedCount() {
    return remembered.size();
  }

  private void remember(final RouteDecision decision) {
    if (decision.sessionId() == null) return;
    final long now = clock.getAsLong();
    remembered.values().removeIf(e -> isExpired(e, now));
    remembered.put(key(decision.sessionId(), decision.prompt()), new Remembered(decision, now));
  }

  private static boolean isExpired(final Remembered entry, final long now) {
    return now - entry.at() > CACHE_TTL_MS;
  }

  private static String key(final String sessionId, final String prompt) {
    return sessionId + '\u0000' + prompt;
  }
}
