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

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import net.blantz.airouter.agents.FusionJudge;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * {@code fusion} (Ai-router#56): the same question to a panel of different models at once ({@link
 * FusionPanel}), then one answer written from theirs by {@link FusionJudge}, with a note of who was
 * asked. Only a request that names the alias gets it; the classifier never chooses it.
 *
 * <p>A member that fails or does not answer within {@code cluster.fusion.member-timeout} is left
 * out. With fewer than two answers, or while the art or music server holds a model, the request is
 * answered by brainiac alone and says so.
 */
@Component
public class FusionRouteHandler implements RouteHandler {

  private static final Logger log = LoggerFactory.getLogger(FusionRouteHandler.class);

  /** Runs the panel: each member blocks on a network call for up to minutes. */
  private static final ExecutorService PANEL_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

  private final FusionProperties props;
  private final FusionPanel panel;
  private final FusionJudge judge;
  private final StrongAnswerService strong;
  private final ConversationMemoryService memory;

  /** A panel member's answer. */
  private record Opinion(String name, String text) {}

  /**
   * Creates the handler.
   *
   * @param props {@code cluster.fusion.*}
   * @param panel the panel
   * @param judge writes the one answer
   * @param strong the brainiac answer, when the panel cannot be used
   * @param memory records the exchange in the session
   */
  public FusionRouteHandler(
      final FusionProperties props,
      final FusionPanel panel,
      final FusionJudge judge,
      final StrongAnswerService strong,
      final ConversationMemoryService memory) {
    this.props = props;
    this.panel = panel;
    this.judge = judge;
    this.strong = strong;
    this.memory = memory;
  }

  @Override
  public Role role() {
    return Role.FUSION;
  }

  @Override
  public String label() {
    return "Fusion (panel + judge)";
  }

  /**
   * Answers with the panel and the judge, without the progress lines.
   *
   * @throws IllegalStateException when the alias is off
   */
  @Override
  public String answer(final RouteDecision decision, final String sid, final String prompt) {
    final StringBuilder out = new StringBuilder();
    run(decision, sid, prompt, out::append, false);
    return out.toString();
  }

  @Override
  public boolean streams() {
    return true;
  }

  /**
   * Streams a line as each panel member answers or is left out, then the judge's answer as it is
   * written.
   *
   * @throws IllegalStateException when the alias is off
   */
  @Override
  public void stream(
      final RouteDecision decision,
      final String sid,
      final String prompt,
      final Consumer<String> onText) {
    run(decision, sid, prompt, onText, true);
  }

  private void run(
      final RouteDecision decision,
      final String sid,
      final String prompt,
      final Consumer<String> onText,
      final boolean progress) {
    if (!props.isEnabled()) {
      log.warn("Dispatch: 'fusion' model requested but off session={}", sid);
      throw new IllegalStateException(
          "The 'fusion' model is off; set cluster.fusion.enabled=true on the router.");
    }
    if (panel.held()) {
      onText.accept(
          "> Fusion is not offered while pictures or music are being made;"
              + " this is the brainiac answer alone.\n\n");
      brainiac(decision, sid, prompt, onText, progress);
      return;
    }
    final List<FusionPanel.Member> members = panel.members();
    final Consumer<String> lines = progress ? onText : line -> {};
    lines.accept("> Asking " + names(members) + "…\n");
    final List<Opinion> opinions = ask(sid, members, prompt, lines);
    if (opinions.size() < 2) {
      onText.accept(
          "> Only "
              + opinions.size()
              + " of "
              + members.size()
              + " panel members answered, so this is the brainiac answer alone.\n\n");
      brainiac(decision, sid, prompt, onText, progress);
      return;
    }
    lines.accept("\n");
    final StringBuilder answer = new StringBuilder();
    final Consumer<String> both =
        text -> {
          answer.append(text);
          onText.accept(text);
        };
    StreamAwait.forward(judge.merge(question(prompt, opinions)), both, "fusion judge");
    both.accept(
        "\n\n---\n*Fusion: "
            + opinions.size()
            + " of "
            + members.size()
            + " answered ("
            + String.join(", ", opinions.stream().map(Opinion::name).toList())
            + "); one answer written from theirs by brainiac.*");
    memory.recordToMemory(prompt, answer.toString(), sid);
  }

  /** Asks every member at once and keeps the answers that came in time, in the panel's order. */
  private List<Opinion> ask(
      final String sid,
      final List<FusionPanel.Member> members,
      final String prompt,
      final Consumer<String> lines) {
    final long start = System.nanoTime();
    final long deadline = start + props.getMemberTimeout().toNanos();
    final List<CompletableFuture<String>> asked = new ArrayList<>();
    for (final FusionPanel.Member member : members) {
      asked.add(
          CompletableFuture.supplyAsync(
              net.blantz.airouter.metrics.Spans.carrying(
                  net.blantz.airouter.feedback.RequestTrace.carrying(() -> askOne(member, prompt))),
              PANEL_EXECUTOR));
    }
    final List<Opinion> opinions = new ArrayList<>();
    for (int i = 0; i < members.size(); i++) {
      final String name = members.get(i).name();
      final String why = collect(name, asked.get(i), deadline, opinions);
      final long seconds = Duration.ofNanos(System.nanoTime() - start).toSeconds();
      if (why == null) {
        lines.accept("> " + name + " answered (" + seconds + " s)\n");
      } else {
        log.warn("Fusion: {} left out session={} — {}", name, sid, why);
        lines.accept("> " + name + " left out: " + why + "\n");
      }
    }
    return opinions;
  }

  private static String askOne(final FusionPanel.Member member, final String prompt) {
    try {
      return member.asker().ask(prompt);
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e.getMessage(), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted", e);
    }
  }

  /** Adds the member's answer to {@code opinions}, or returns why it is left out. */
  private static @org.jspecify.annotations.Nullable String collect(
      final String name,
      final CompletableFuture<String> asked,
      final long deadline,
      final List<Opinion> opinions) {
    String why = null;
    try {
      final String text =
          asked.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
      if (text == null || text.isBlank()) {
        why = "answered nothing";
      } else {
        opinions.add(new Opinion(name, text.strip()));
      }
    } catch (TimeoutException e) {
      asked.cancel(true);
      why = "too slow";
    } catch (ExecutionException e) {
      why = "failed";
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      asked.cancel(true);
      why = "interrupted";
    }
    return why;
  }

  private void brainiac(
      final RouteDecision decision,
      final String sid,
      final String prompt,
      final Consumer<String> onText,
      final boolean progress) {
    if (progress && strong.streams()) {
      strong.stream(decision, sid, prompt, onText);
    } else {
      onText.accept(strong.generate(decision, sid, prompt));
    }
  }

  private static String names(final List<FusionPanel.Member> members) {
    return String.join(", ", members.stream().map(FusionPanel.Member::name).toList());
  }

  /** The judge's input: the question, then each answer under a neutral heading. */
  private static String question(final String prompt, final List<Opinion> opinions) {
    final StringBuilder text = new StringBuilder("Question:\n").append(prompt);
    for (int i = 0; i < opinions.size(); i++) {
      text.append("\n\n=== Answer ").append(i + 1).append(" ===\n").append(opinions.get(i).text());
    }
    return text.toString();
  }
}
