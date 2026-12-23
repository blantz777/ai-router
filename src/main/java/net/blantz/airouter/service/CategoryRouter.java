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

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import net.blantz.airouter.config.LocalConfig;
import net.blantz.airouter.skills.SkillMatcher;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Runs a routing category: the keyword-tool step, then the category's {@link RouteHandler} (one per
 * {@link Role}; a category without one — including {@code auto} and unknown names — goes to
 * FastAgent), with the dispatch and timing logs. Also the default route for a request no alias or
 * registry model claimed: FastAgent, or with {@code cluster.routing.auto-upgrade} whatever the
 * classifier picks.
 */
@Component
public class CategoryRouter {

  private static final Logger log = LoggerFactory.getLogger(CategoryRouter.class);

  private final Map<Role, RouteHandler> handlers = new EnumMap<>(Role.class);
  private final RouteHandler fast;
  private final KeywordToolDispatcher tools;
  private final RouteResolver resolver;
  private final StrongAnswerService strong;
  private final LocalConfig localConfig;
  private final boolean autoUpgrade;
  private SkillMatcher skills;

  /**
   * Creates the router.
   *
   * @param handlers one handler per role; must include {@link Role#FAST}
   * @param tools the keyword-tool step
   * @param resolver classifies the default route
   * @param strong the default route's brainiac upgrade
   * @param localConfig names the fast model in the log
   * @param autoUpgrade {@code cluster.routing.auto-upgrade} (default {@code true}): the default
   *     route consults the classifier instead of always using FastAgent
   */
  public CategoryRouter(
      final List<RouteHandler> handlers,
      final KeywordToolDispatcher tools,
      final RouteResolver resolver,
      final StrongAnswerService strong,
      final LocalConfig localConfig,
      @Value("${cluster.routing.auto-upgrade:true}") final boolean autoUpgrade) {
    for (final RouteHandler handler : handlers) {
      if (this.handlers.putIfAbsent(handler.role(), handler) != null) {
        throw new IllegalArgumentException("Two route handlers for role " + handler.role());
      }
    }
    final RouteHandler fastHandler = this.handlers.get(Role.FAST);
    if (fastHandler == null) throw new IllegalArgumentException("No route handler for role FAST");
    this.fast = fastHandler;
    this.tools = tools;
    this.resolver = resolver;
    this.strong = strong;
    this.localConfig = localConfig;
    this.autoUpgrade = autoUpgrade;
  }

  /**
   * Adds matching Agent Skills' instructions to each prompt a handler answers. Optional: without it
   * (tests, no skills) prompts go to the handlers unchanged.
   *
   * @param skills the skill matcher
   */
  @Autowired(required = false)
  public void setSkillMatcher(final SkillMatcher skills) {
    this.skills = skills;
  }

  /**
   * Returns the prompt a model sees: the user's prompt plus any matching skill's instructions.
   *
   * @param prompt the user prompt
   * @return the prompt, with skill instructions appended when a skill matches
   */
  public String withSkills(final String prompt) {
    final String withSkill = skills == null ? prompt : skills.inject(prompt);
    // Ai-router#15: remembered facts that bear on the prompt, matched against the prompt alone.
    return durable == null ? withSkill : withSkill + durable.block(prompt);
  }

  /** Remembered facts (Ai-router#15); none in tests that don't set it. */
  private net.blantz.airouter.memory.DurableMemory durable;

  /**
   * Adds remembered facts to the prompts this router sends (Ai-router#15).
   *
   * @param durable the durable memory
   */
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setDurableMemory(final net.blantz.airouter.memory.DurableMemory durable) {
    this.durable = durable;
  }

  /**
   * Returns the handler for a routing category; FastAgent's for a category no handler answers.
   *
   * @param category a routing category (may be {@code null})
   * @return the handler
   */
  public RouteHandler handler(final @Nullable String category) {
    final Role role = Role.fromKey(category);
    return role == null ? fast : handlers.getOrDefault(role, fast);
  }

  /**
   * Answers a prompt in a category: a pending confirmation or an MCP tool match answers it without
   * an agent, anything else goes to the category's handler.
   *
   * @param decision the request's route decision
   * @param category the routing category
   * @param sid the session id
   * @param prompt the user prompt
   * @return the answer
   */
  public String route(
      final RouteDecision decision,
      final @Nullable String category,
      final String sid,
      final String prompt) {
    final Optional<String> handled = tools.toolStep(decision, sid, prompt);
    if (handled.isPresent()) return handled.get();
    final RouteHandler handler = handler(category);
    net.blantz.airouter.feedback.RequestTrace.route(category);
    log.info("Dispatch: category='{}' → {} session={}", category, handler.label(), sid);
    final long t = System.currentTimeMillis();
    final String result;
    try {
      result = handler.answer(decision.afterToolStep(), sid, withSkills(prompt));
    } catch (RagRouteHandler.NoDocuments e) {
      logNoDocuments(sid);
      return route(decision.afterEmptySearch(), Role.STRONG.key(), sid, prompt);
    }
    log.info(
        "Dispatch: category='{}' completed in {}ms session={}",
        category,
        System.currentTimeMillis() - t,
        sid);
    return result;
  }

  /**
   * Streams a category's answer. A handler that streams (rag, plan, code, review; brainiac on the
   * local StrongAgent) hands each piece to {@code onText} as it is written; every other category,
   * and a prompt answered by a pending confirmation or an MCP tool, arrives as one piece.
   *
   * @param decision the request's route decision
   * @param category the routing category
   * @param sid the session id
   * @param prompt the user prompt
   * @param onText receives each piece of the answer, in order
   */
  public void stream(
      final RouteDecision decision,
      final String category,
      final String sid,
      final String prompt,
      final Consumer<String> onText) {
    final RouteHandler handler = handler(category);
    if (!handler.streams()) {
      onText.accept(route(decision, category, sid, prompt));
      return;
    }
    final Optional<String> handled = tools.toolStep(decision, sid, prompt);
    if (handled.isPresent()) {
      onText.accept(handled.get());
      return;
    }
    final long t = System.currentTimeMillis();
    try {
      handler.stream(decision.afterToolStep(), sid, withSkills(prompt), onText);
    } catch (RagRouteHandler.NoDocuments e) {
      logNoDocuments(sid);
      stream(decision.afterEmptySearch(), Role.STRONG.key(), sid, prompt, onText);
      return;
    }
    log.info(
        "Dispatch: category='{}' completed in {}ms (streamed) session={}",
        category,
        System.currentTimeMillis() - t,
        sid);
  }

  // The knowledge base looked close (the RAG probe) but nothing survived reranking: StrongAgent
  // answers from what it knows, searching the web where it would, rather than "no document
  // matched".
  private static void logNoDocuments(final String sid) {
    log.info("Dispatch: RAG found nothing after reranking → StrongAgent session={}", sid);
    net.blantz.airouter.feedback.RequestTrace.route(Role.STRONG.key());
  }

  /**
   * Answers with FastAgent after the keyword-tool step (skipped when it already ran).
   *
   * @param decision the request's route decision
   * @param sid the session id
   * @param prompt the user prompt
   * @return the answer
   */
  public String fast(final RouteDecision decision, final String sid, final String prompt) {
    final Optional<String> handled = tools.toolStep(decision, sid, prompt);
    if (handled.isPresent()) return handled.get();
    return fast.answer(decision.afterToolStep(), sid, withSkills(prompt));
  }

  /**
   * The default route: the keyword-tool step (unless it already ran), then FastAgent, or with
   * {@code cluster.routing.auto-upgrade} the classifier's pick — StrongAgent for {@code brainiac},
   * the category route for another specialist. The classifier runs only when no tool answered.
   *
   * @param decision the request's route decision (classified here if it isn't yet)
   * @param sid the session id
   * @param prompt the user prompt
   * @return the answer
   */
  public String fastOrStrong(final RouteDecision decision, final String sid, final String prompt) {
    final Optional<String> handled = tools.toolStep(decision, sid, prompt);
    if (handled.isPresent()) return handled.get();
    final RouteDecision routed = decision.afterToolStep();
    if (autoUpgrade) {
      final RouteDecision classified = resolver.classified(routed);
      final String category = classified.category();
      if (Role.STRONG.key().equals(category)) {
        log.info("Dispatch: auto-upgrade → StrongAgent (classifier='brainiac') session={}", sid);
        return strong.generate(classified, sid, withSkills(prompt));
      }
      if (!Role.FAST.key().equals(category)) {
        // classifier picked a specialist (code/plan/review/rag) — honour it
        log.info("Dispatch: auto-upgrade → category='{}' session={}", category, sid);
        return route(classified, category, sid, prompt);
      }
    }
    net.blantz.airouter.feedback.RequestTrace.route(Role.FAST.key());
    log.info("Dispatch: → FastAgent ({}) session={}", localConfig.getDefaultModelName(), sid);
    return fast.answer(routed, sid, withSkills(prompt));
  }
}
