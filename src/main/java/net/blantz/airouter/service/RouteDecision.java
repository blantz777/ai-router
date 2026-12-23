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

import dev.langchain4j.invocation.InvocationParameters;
import java.time.Instant;
import net.blantz.airouter.classifier.FollowUp;
import net.blantz.airouter.classifier.PromptClassifier;
import org.jspecify.annotations.Nullable;

/**
 * Everything routing works out about one request, computed once by {@link RouteResolver} and handed
 * to every step that needs it, so no step re-reads memory, re-classifies or re-detects tools.
 *
 * <p>The {@code auto} classification (classifier plus RAG probe) is the only expensive part and is
 * filled in lazily by {@link RouteResolver#classified}: a request answered by a tool, or one routed
 * by alias or registry, never pays for it.
 *
 * @param prompt the user prompt
 * @param sessionId the session the decision was made for ({@code null} for a sessionless streaming
 *     resolve)
 * @param modelHint the model the client asked for (may be {@code null})
 * @param role the short alias the hint names, or {@code null} for a registry model or no hint
 * @param routingText the text to route by: the prompt, or a follow-up joined to its previous
 *     question
 * @param searchText the knowledge-base query (see {@link ConversationMemoryService#searchText})
 * @param promptVerdict the classifier's decision on the prompt alone (no log line written)
 * @param directTool the MCP tool the prompt names by keyword, or {@code null}
 * @param contextTool the MCP tool the prompt names together with the session's previous user turn,
 *     or {@code null} (only looked for when there is no direct match)
 * @param confirmationReply whether this prompt answers a pending tool confirmation with a bare yes
 *     or no, as of resolution (the pending call is consumed only when the route executes)
 * @param category the resolved routing category: the alias's category, the classifier's choice once
 *     {@link RouteResolver#classified classified}, or {@code null}
 * @param verdict the classifier's decision on {@link #routingText} once classified, else {@code
 *     null}
 * @param toolStepDone whether this request's keyword-tool step has already run (and did not
 *     answer): later steps then route straight to the agent, so a pending confirmation is never
 *     consumed twice and a failed tool never runs a second time
 * @param knowledgeBaseSearched whether the RAG route already searched the knowledge base for this
 *     request and nothing survived
 * @param rewrite the small model's standalone search query, a second search lane ({@link
 *     SearchRewrite#NONE} when rewriting is off or there is no history)
 * @param publishedSince for a news question answered from the knowledge base instead of a web
 *     search, the earliest publish time its retrieval keeps (Ai-router#31); else {@code null}
 */
public record RouteDecision(
    String prompt,
    String sessionId,
    @Nullable String modelHint,
    @Nullable Role role,
    String routingText,
    String searchText,
    PromptClassifier.Decision promptVerdict,
    @Nullable String directTool,
    @Nullable String contextTool,
    boolean confirmationReply,
    @Nullable String category,
    PromptClassifier.@Nullable Decision verdict,
    boolean toolStepDone,
    boolean knowledgeBaseSearched,
    SearchRewrite rewrite,
    @Nullable Instant publishedSince) {

  /** A missing rewrite is {@link SearchRewrite#NONE}. */
  public RouteDecision {
    if (rewrite == null) rewrite = SearchRewrite.NONE;
  }

  /** A decision without a date limit. */
  @SuppressWarnings("PMD.ExcessiveParameterList")
  public RouteDecision(
      final String prompt,
      final String sessionId,
      final @Nullable String modelHint,
      final @Nullable Role role,
      final String routingText,
      final String searchText,
      final PromptClassifier.Decision promptVerdict,
      final @Nullable String directTool,
      final @Nullable String contextTool,
      final boolean confirmationReply,
      final @Nullable String category,
      final PromptClassifier.@Nullable Decision verdict,
      final boolean toolStepDone,
      final boolean knowledgeBaseSearched,
      final SearchRewrite rewrite) {
    this(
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
        verdict,
        toolStepDone,
        knowledgeBaseSearched,
        rewrite,
        null);
  }

  /**
   * A decision before the knowledge base has been searched for it (every one but a RAG handoff).
   */
  public RouteDecision(
      final String prompt,
      final String sessionId,
      final @Nullable String modelHint,
      final @Nullable Role role,
      final String routingText,
      final String searchText,
      final PromptClassifier.Decision promptVerdict,
      final @Nullable String directTool,
      final @Nullable String contextTool,
      final boolean confirmationReply,
      final @Nullable String category,
      final PromptClassifier.@Nullable Decision verdict,
      final boolean toolStepDone) {
    this(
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
        verdict,
        toolStepDone,
        false,
        SearchRewrite.NONE);
  }

  /**
   * This decision once the RAG route searched the knowledge base and nothing survived reranking:
   * the agent it is handed to doesn't search again ({@link FollowUp#NO_RETRIEVAL}).
   *
   * @return the decision, marked
   */
  public RouteDecision afterEmptySearch() {
    return new RouteDecision(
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
        verdict,
        true,
        true,
        rewrite,
        publishedSince);
  }

  /**
   * Whether the user asked for the knowledge base by name (the {@code rag} alias), so its answer
   * stands even when nothing matched.
   *
   * @return {@code true} for an explicit RAG request
   */
  public boolean explicitRag() {
    return role == Role.RAG;
  }

  /** Session-id suffix of Gemini complexity-rubric scorer calls, which are never tool-routed. */
  static final String SCORER_SUFFIX = ":scorer";

  /**
   * Whether this is a scorer session (Gemini complexity rubric), excluded from tool routing.
   *
   * @return {@code true} for a {@code :scorer} session
   */
  public boolean isScorer() {
    return sessionId != null && sessionId.endsWith(SCORER_SUFFIX);
  }

  /**
   * Whether the {@code auto} classification has run.
   *
   * @return {@code true} once {@link RouteResolver#classified} filled in {@link #category}
   */
  public boolean isClassified() {
    return verdict != null;
  }

  /**
   * Whether the routing text joins the prompt to its previous question. Compared with what the user
   * typed ({@link RouteResolver#typedText}: no attached code, no request to speak the answer),
   * since the routing text starts from that, not from the raw prompt.
   *
   * @return {@code true} for a follow-up or continuation
   */
  public boolean isJoined() {
    return !routingText.equals(RouteResolver.typedText(prompt));
  }

  /**
   * Per-call agent parameters carrying the knowledge-base query when it differs from the prompt (a
   * follow-up or continuation joined to its previous question, or a source question's topic), so
   * retrieval searches for what the conversation is about rather than "the course" alone. A new
   * instance each call: agents may add their own entries.
   *
   * @return the invocation parameters
   */
  public InvocationParameters searchParams() {
    final InvocationParameters params = new InvocationParameters();
    // Always: the prompt an agent sees may have skill instructions or remembered facts added
    // (CategoryRouter.withSkills), which would otherwise be searched and reranked too.
    params.put(FollowUp.SEARCH_TEXT, searchText);
    if (knowledgeBaseSearched) {
      params.put(FollowUp.NO_RETRIEVAL, Boolean.TRUE);
    } else {
      final String second = searchRewrite();
      if (second != null) params.put(FollowUp.SEARCH_REWRITE, second);
    }
    if (publishedSince != null) params.put(FollowUp.PUBLISHED_SINCE, publishedSince);
    return params;
  }

  /**
   * The rewrite's query as a second search lane, waiting for it if it is still running.
   *
   * @return the query, or {@code null}: none, or the same as {@link #searchText}
   */
  public @Nullable String searchRewrite() {
    final String query = rewrite.query();
    return query == null || query.equalsIgnoreCase(searchText.strip()) ? null : query;
  }

  /**
   * Returns this decision with a rewrite to search beside the rules' text.
   *
   * @param withRewrite the rewrite
   * @return the decision
   */
  RouteDecision withRewrite(final SearchRewrite withRewrite) {
    return new RouteDecision(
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
        verdict,
        toolStepDone,
        knowledgeBaseSearched,
        withRewrite,
        publishedSince);
  }

  /**
   * Returns this decision with the {@code auto} classification filled in.
   *
   * @param resolved the routing category
   * @param decided the classifier's decision on the routing text
   * @return the classified decision
   */
  RouteDecision classifiedAs(final String resolved, final PromptClassifier.Decision decided) {
    return new RouteDecision(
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
        resolved,
        decided,
        toolStepDone,
        knowledgeBaseSearched,
        rewrite,
        publishedSince);
  }

  /**
   * Returns this decision marked as past the keyword-tool step.
   *
   * @return the marked decision ({@code this} when already marked)
   */
  RouteDecision afterToolStep() {
    if (toolStepDone) return this;
    return new RouteDecision(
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
        verdict,
        true,
        knowledgeBaseSearched,
        rewrite,
        publishedSince);
  }

  /**
   * Returns this decision as a news question answered from the knowledge base (Ai-router#31): no
   * keyword tool (the web search it matched), the {@code rag} route, and retrieval limited to
   * chunks published since {@code since}.
   *
   * @param since the earliest publish time
   * @return the decision, classified as {@code rag}
   */
  RouteDecision recentNews(final Instant since) {
    return new RouteDecision(
        prompt,
        sessionId,
        modelHint,
        role,
        routingText,
        searchText,
        promptVerdict,
        null,
        null,
        confirmationReply,
        "rag",
        new PromptClassifier.Decision(
            "rag", "a news question the knowledge base has recent items for", false),
        toolStepDone,
        knowledgeBaseSearched,
        rewrite,
        since);
  }
}
