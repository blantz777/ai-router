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
import java.util.function.Supplier;
import net.blantz.airouter.agents.StrongAgent;
import net.blantz.airouter.cloud.CloudBlockedException;
import net.blantz.airouter.cloud.CloudGate;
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
  private static final String NONE = "none";
  private static final String GROQ = "groq";
  private static final Set<String> PROVIDERS = Set.of(GROQ, "gemini", "anthropic", LOCAL);

  /** A cloud provider a flagged local answer can be escalated to. */
  private record Escalation(String label, Function<String, String> answer) {}

  private final StrongAgent strongAgent;
  private final GroqService groqService;
  private final GeminiCloudService geminiService;
  private final AnthropicCloudService anthropicCloudService;
  private final AnswerVerifier verifier;
  private final String brainiacProvider;
  private final String escalateTo;

  /**
   * Creates the service.
   *
   * @param strongAgent the local strong agent ({@code role=brainiac})
   * @param groqService Groq cloud provider (may be {@code null})
   * @param geminiService Gemini cloud provider (may be {@code null})
   * @param anthropicCloudService Anthropic cloud provider (may be {@code null})
   * @param verifier the verification pass on local answers
   * @param brainiacProvider {@code cluster.brainiac.provider}: {@code groq}, {@code gemini}, {@code
   *     anthropic} or {@code local} (default, also for {@code null} or an unrecognised value, so a
   *     missing or mistyped setting never sends answers off the LAN)
   * @param escalateTo {@code cluster.cloud.escalate-to}: the cloud provider a flagged local answer
   *     is escalated to ({@code anthropic}, {@code gemini}, {@code groq}), or {@code none}
   */
  public StrongAnswerService(
      final StrongAgent strongAgent,
      final GroqService groqService,
      final GeminiCloudService geminiService,
      final AnthropicCloudService anthropicCloudService,
      final AnswerVerifier verifier,
      @Value("${cluster.brainiac.provider:local}") final String brainiacProvider,
      @Value("${cluster.cloud.escalate-to:anthropic}") final String escalateTo) {
    this.strongAgent = strongAgent;
    this.groqService = groqService;
    this.geminiService = geminiService;
    this.anthropicCloudService = anthropicCloudService;
    this.verifier = verifier;
    this.brainiacProvider = normalizeProvider(brainiacProvider);
    this.escalateTo = escalateTo != null ? escalateTo.strip().toLowerCase(Locale.ROOT) : NONE;
  }

  private static String normalizeProvider(final String configured) {
    if (configured == null) {
      return LOCAL;
    }
    final String provider = configured.strip().toLowerCase(Locale.ROOT);
    if (!PROVIDERS.contains(provider)) {
      log.warn("Unknown cluster.brainiac.provider '{}' — using the local StrongAgent", configured);
      return LOCAL;
    }
    return provider;
  }

  /**
   * The configured provider, lower-cased; {@code local} when it was missing or unrecognised.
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
    return switch (brainiacProvider) {
      case "gemini" ->
          generateViaCloud(
              "Gemini",
              geminiService != null && geminiService.isEnabled(),
              () -> geminiService.generate(prompt, sid),
              decision,
              sid,
              prompt);
      case "anthropic" ->
          generateViaCloud(
              "Anthropic",
              anthropicCloudService != null && anthropicCloudService.isEnabled(),
              () -> anthropicCloudService.generate(prompt, sid),
              decision,
              sid,
              prompt);
      case GROQ ->
          generateViaCloud(
              "Groq",
              groqService != null && groqService.isEnabled(),
              () -> groqService.generate(prompt, sid),
              decision,
              sid,
              prompt);
      default -> localStrong(decision, sid, prompt);
    };
  }

  /**
   * Tries a cloud "brainiac" provider when enabled, falling back to the local StrongAgent +
   * verification pipeline if the provider is disabled or the call throws.
   */
  private String generateViaCloud(
      final String label,
      final boolean enabled,
      final Supplier<String> call,
      final RouteDecision decision,
      final String sid,
      final String prompt) {
    if (enabled) {
      log.info("StrongGenerate: using {} session={}", label, sid);
      try {
        return CloudGate.because("brainiac-provider", call);
      } catch (CloudBlockedException e) {
        log.info("StrongGenerate: {} skipped session={} — {}", label, sid, e.getMessage());
      } catch (Exception e) {
        log.warn(
            "StrongGenerate: {} failed session={} — falling back to local StrongAgent",
            label,
            sid,
            e);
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
    final Escalation escalation = escalation(prompt);
    return verifier.apply(
            sid, prompt, result.content(), escalation == null ? null : escalation.answer())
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
    final Escalation escalation = escalation(prompt);
    if (escalation == null) return;
    try {
      final String second = escalation.answer().apply(flagged);
      if (second != null && !second.isBlank()) {
        onText.accept(
            "\n\n---\n**Second opinion from "
                + escalation.label()
                + "** (the answer above was flagged):\n\n"
                + second);
      }
    } catch (Exception e) {
      log.warn("Escalation: {} failed session={} — {}", escalation.label(), sid, e.toString());
    }
  }

  /**
   * The cloud provider a flagged local answer goes to ({@code cluster.cloud.escalate-to}), when it
   * has a key and the cloud gate lets calls out; else {@code null}. It answers the question afresh,
   * without the session's history (the session already holds this turn with the local answer).
   */
  private @Nullable Escalation escalation(final String prompt) {
    switch (escalateTo) {
      case "anthropic":
        if (anthropicCloudService != null
            && anthropicCloudService.isEnabled()
            && !anthropicCloudService.isBlocked()) {
          return new Escalation(
              "Claude", flagged -> escalate(() -> anthropicCloudService.generate(prompt)));
        }
        return null;
      case "gemini":
        if (geminiService != null && geminiService.isEnabled() && !geminiService.isBlocked()) {
          return new Escalation(
              "Gemini", flagged -> escalate(() -> geminiService.generate(prompt)));
        }
        return null;
      case "groq":
        if (groqService != null && groqService.isEnabled() && !groqService.isBlocked()) {
          return new Escalation("Groq", flagged -> escalate(() -> groqService.generate(prompt)));
        }
        return null;
      default:
        return null;
    }
  }

  private static String escalate(final Supplier<String> call) {
    return CloudGate.because("verification-flagged", call);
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
