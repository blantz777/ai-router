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

import dev.langchain4j.rag.content.Content;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.tool.ToolExecution;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;
import net.blantz.airouter.agents.StrongAgent;
import net.blantz.airouter.cloud.CloudBlockedException;
import net.blantz.airouter.cloud.CloudChain;
import net.blantz.airouter.cloud.CloudChainException;
import net.blantz.airouter.rag.RagSources;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Strong ("brainiac") answers from whichever provider {@code cluster.brainiac.provider} selects —
 * {@code "groq"}, {@code "gemini"}, {@code "anthropic"}, or {@code "local"} (default). A configured
 * cloud provider is used as a full replacement (no separate verification pass — Groq, Gemini and
 * Anthropic are already stronger or differently-grounded than the local model). The local {@link
 * StrongAgent} answers when {@code local} is selected, or when the selected provider is disabled or
 * its call fails, followed by the {@link AnswerVerifier} pass unless the answer is grounded.
 */
@Component
public class StrongAnswerService {

  private static final Logger log = LoggerFactory.getLogger(StrongAnswerService.class);

  private static final String LOCAL = "local";
  private static final Set<String> PROVIDERS = Set.of("groq", "gemini", "anthropic", "openrouter");

  private final StrongAgent strongAgent;
  private final CloudChain chain;
  private final AnswerVerifier verifier;
  private final String brainiacProvider;

  /**
   * Creates the service.
   *
   * @param strongAgent the local strong agent ({@code role=brainiac})
   * @param chain the cloud chains (may be {@code null}: everything stays local)
   * @param verifier the verification pass on local answers
   * @param brainiacProvider {@code cluster.brainiac.provider}: {@code local} (default, also for
   *     {@code null} or a value that names an unknown provider, so a missing or mistyped setting
   *     never sends answers off the LAN), or a chain of cloud providers asked in order ({@code
   *     groq}, {@code gemini}, {@code anthropic}, {@code openrouter:<model>}, comma-separated)
   */
  public StrongAnswerService(
      final StrongAgent strongAgent,
      final CloudChain chain,
      final AnswerVerifier verifier,
      @Value("${cluster.brainiac.provider:local}") final String brainiacProvider) {
    this.strongAgent = strongAgent;
    this.chain = chain;
    this.verifier = verifier;
    this.brainiacProvider = normalizeProvider(brainiacProvider);
  }

  private static String normalizeProvider(final String configured) {
    if (configured == null) {
      return LOCAL;
    }
    final String provider = configured.strip().toLowerCase(Locale.ROOT);
    if (LOCAL.equals(provider)) {
      return LOCAL;
    }
    for (final String entry : provider.split(",", -1)) {
      final int colon = entry.indexOf(':');
      if (!PROVIDERS.contains((colon < 0 ? entry : entry.substring(0, colon)).strip())) {
        log.warn(
            "Unknown cluster.brainiac.provider '{}' — using the local StrongAgent", configured);
        return LOCAL;
      }
    }
    // A bare provider name is lower-cased; an entry that names a model keeps the model's case.
    return provider.contains(":") ? configured.strip() : provider;
  }

  /**
   * The configured provider or chain of providers; {@code local} when it was missing or
   * unrecognised.
   *
   * @return the effective {@code cluster.brainiac.provider}
   */
  public String provider() {
    return brainiacProvider;
  }

  /**
   * Whether answers stream as they are written: only the local StrongAgent streams; a cloud
   * provider answers in one piece.
   *
   * @return {@code true} for {@code cluster.brainiac.provider=local}
   */
  public boolean streams() {
    return LOCAL.equals(brainiacProvider);
  }

  /**
   * Generates a strong answer with the configured provider, falling back to the local StrongAgent.
   *
   * @param decision the request's route decision (its search text feeds local retrieval)
   * @param sid the session id
   * @param prompt the user prompt
   * @return the answer
   */
  public String generate(final RouteDecision decision, final String sid, final String prompt) {
    if (!LOCAL.equals(brainiacProvider) && chain != null) {
      try {
        final CloudChain.Answer answer =
            chain.generate(brainiacProvider, "brainiac-provider", prompt, sid);
        log.info("StrongGenerate: answered by {} session={}", answer.label(), sid);
        return answer.text();
      } catch (CloudBlockedException e) {
        log.info("StrongGenerate: cloud skipped session={} — {}", sid, e.getMessage());
      } catch (RuntimeException e) {
        log.warn(
            "StrongGenerate: {} failed session={} — falling back to local StrongAgent: {}",
            brainiacProvider,
            sid,
            e.getMessage());
      }
    }
    return localStrong(decision, sid, prompt);
  }

  /**
   * Answers with the local StrongAgent, naming the documents its retrieved chunks came from under
   * the answer as RAG answers do ({@link RagSources}; Ai-router#28). The verification pass (a
   * critic check, plus a rewrite when it flags something: about 16 s) is skipped when the answer is
   * grounded in retrieved chunks or tool results — the verifier only sees the question and the
   * answer, so it can't check those, and second-guessing a fetched course outline from the critic's
   * own knowledge only adds time.
   */
  private String localStrong(final RouteDecision decision, final String sid, final String prompt) {
    final Result<String> result = strongAgent.chat(sid, prompt, decision.searchParams());
    final String cited = RagSources.line(result.sources());
    if (isGrounded(sid, result.sources(), result.toolExecutions())) {
      return result.content() + cited;
    }
    final Function<String, CloudChain.Answer> escalation = escalation(prompt);
    return verifier.apply(
            sid,
            prompt,
            result.content(),
            escalation == null ? null : flagged -> escalation.apply(flagged).text())
        + cited;
  }

  /**
   * Streams a local StrongAgent answer as it is written, instead of the whole answer after up to a
   * minute. Verification can only judge a finished answer, so it runs afterwards: an answer
   * grounded in retrieved chunks or tool results skips it (see {@link #isGrounded}), and otherwise
   * any claims the verifier flags are appended as a short note rather than rewritten (the text has
   * already been shown). The documents its retrieved chunks came from follow the answer, as under a
   * RAG answer ({@link RagSources}).
   *
   * @param decision the request's route decision
   * @param sid the session id
   * @param prompt the user prompt
   * @param onText receives each piece of the answer, in order
   */
  public void stream(
      final RouteDecision decision,
      final String sid,
      final String prompt,
      final Consumer<String> onText) {
    log.info("Dispatch: category='brainiac' → StrongAgent (streaming) session={}", sid);
    final StringBuilder answer = new StringBuilder();
    final List<Content> sources = new CopyOnWriteArrayList<>();
    final List<ToolExecution> tools = new CopyOnWriteArrayList<>();
    final CompletableFuture<Void> done = new CompletableFuture<>();
    final StreamAwait.Cancel cancel = new StreamAwait.Cancel();
    strongAgent
        .chatStream(sid, prompt, decision.searchParams())
        .onRetrieved(sources::addAll)
        .onToolExecuted(tools::add)
        .onPartialResponseWithContext(
            cancel.pieces(
                text -> {
                  answer.append(text);
                  onText.accept(text);
                },
                done))
        .onCompleteResponse(r -> done.complete(null))
        .onError(done::completeExceptionally)
        .start();
    cancel.await(done, "brainiac");
    final String cited = RagSources.line(sources);
    if (!cited.isEmpty()) onText.accept(cited);
    if (isGrounded(sid, sources, tools)) return;
    final String flagged = verifier.flags(sid, prompt, answer.toString());
    if (flagged == null) return;
    onText.accept("\n\n---\n**Verification notes:** " + flagged);
    final Function<String, CloudChain.Answer> escalation = escalation(prompt);
    if (escalation == null) return;
    try {
      final CloudChain.Answer second = escalation.apply(flagged);
      onText.accept(
          "\n\n---\n**Second opinion from "
              + second.label()
              + "** (the answer above was flagged):\n\n"
              + second.text());
    } catch (CloudChainException e) {
      log.info("Second opinion: none session={} — {}", sid, e.getMessage());
    } catch (Exception e) {
      log.warn("Escalation: failed session={} — {}", sid, e.toString());
    }
  }

  /**
   * A fresh answer from the cloud for a flagged local one: the first provider of {@code
   * cluster.cloud.escalate-chain} (or {@code escalate-to}) that answers, when one is ready and the
   * cloud gate lets calls out; else {@code null}. It answers the question afresh, without the
   * session's history (the session already holds this turn with the local answer).
   */
  private @Nullable Function<String, CloudChain.Answer> escalation(final String prompt) {
    if (chain == null || !chain.available(chain.escalateChain())) return null;
    return flagged -> chain.generate(chain.escalateChain(), "verification-flagged", prompt, null);
  }

  /**
   * Returns whether a StrongAgent answer drew on retrieved knowledge-base chunks or a tool call
   * that succeeded (only while verification is on), logging the skip of the verification pass when
   * it did.
   */
  private boolean isGrounded(
      final String sid, final List<Content> sources, final List<ToolExecution> tools) {
    final int chunks = sources == null ? 0 : sources.size();
    final long toolsOk = tools == null ? 0 : tools.stream().filter(e -> !e.hasFailed()).count();
    final boolean grounded = verifier.isEnabled() && (chunks > 0 || toolsOk > 0);
    if (grounded) {
      log.info(
          "Verification: skipped — answer grounded in {} chunk(s) and {} tool result(s) session={}",
          chunks,
          toolsOk,
          sid);
    }
    return grounded;
  }
}
