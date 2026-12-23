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

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.notMatching;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static net.blantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.util.ArrayList;
import java.util.List;
import net.blantz.airouter.config.LocalConfig;
import net.blantz.airouter.config.LogCapture;
import net.blantz.protocol.backend.ChatTurn;
import net.blantz.protocol.backend.ClientDisconnectedException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The live fast stream against a WireMock Ollama. */
@DisplayName("FastStreamService")
class FastStreamServiceTest {

  private static WireMockServer ollama;

  private final LocalConfig localConfig = mock(LocalConfig.class);
  private FastStreamService service;
  private final List<String> tokens = new ArrayList<>();

  @BeforeAll
  static void start() {
    ollama =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    ollama.start();
  }

  @AfterAll
  static void stop() {
    ollama.stop();
  }

  @BeforeEach
  void setUp() {
    ollama.resetAll();
    when(localConfig.getDefaultModelUrl()).thenReturn("http://" + LOOPBACK + ":" + ollama.port());
    when(localConfig.getDefaultModelName()).thenReturn("qwen-fast");
    when(localConfig.getDefaultModelTimeout()).thenReturn("30s");
    when(localConfig.getSystemMessage()).thenReturn("SYS");
    service = new FastStreamService(localConfig, 30, 8192, 2048);
  }

  private static String line(final String content, final boolean done) {
    return "{\"message\":{\"role\":\"assistant\",\"content\":\""
        + content
        + "\"},\"done\":"
        + done
        + "}\n";
  }

  private void respond(final int status, final String body) {
    ollama.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(
                aResponse()
                    .withStatus(status)
                    .withHeader("Content-Type", "application/x-ndjson")
                    .withBody(body)));
  }

  private int stream(final List<ChatTurn> history, final String model) {
    return service.stream("s", history, "hello", List.of(), model, tokens::add);
  }

  @Test
  @DisplayName("streamFrom: any node and model; num_ctx and think only when the target sets them")
  void streamsFromAnotherNode() {
    respond(200, line("Hi", false) + line("", true));
    final String url = "http://" + LOOPBACK + ":" + ollama.port();
    assertEquals(
        1,
        service.streamFrom(
            new FastStreamService.Target(url, "other:7b", null, "20s", null),
            "s",
            List.of(new ChatTurn("user", "before"), new ChatTurn("assistant", "reply")),
            "hello",
            List.of(),
            tokens::add));
    service.streamFrom(
        new FastStreamService.Target(url, "main:7b", 4096, "20s", true),
        null,
        List.of(),
        "hello",
        List.of(),
        tokens::add);
    assertEquals(List.of("Hi", "Hi"), tokens);
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(matchingJsonPath("$.model", equalTo("other:7b")))
            .withRequestBody(matchingJsonPath("$.messages[1].content", equalTo("before")))
            .withRequestBody(notMatching(".*num_ctx.*"))
            .withRequestBody(notMatching(".*\"think\".*")));
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(matchingJsonPath("$.model", equalTo("main:7b")))
            .withRequestBody(matchingJsonPath("$.options.num_ctx", equalTo("4096")))
            .withRequestBody(matchingJsonPath("$.think", equalTo("true"))));
  }

  @Test
  @DisplayName("hands over each non-empty token and returns the count")
  void streamsTokens() {
    respond(200, line("Hel", false) + line("", false) + line("lo", false) + line("", true));
    assertAll(
        () -> assertEquals(2, stream(List.of(), null)),
        () -> assertEquals(List.of("Hel", "lo"), tokens));
  }

  @Test
  @DisplayName("reports Ollama's eval_count from the final chunk when it sends one")
  void reportsEvalCount() {
    respond(
        200,
        line("Hel", false)
            + line("lo", false)
            + "{\"message\":{\"role\":\"assistant\",\"content\":\"\"},\"done\":true,"
            + "\"eval_count\":7,\"prompt_eval_count\":42}\n");
    assertEquals(7, stream(List.of(), null));
    assertEquals(List.of("Hel", "lo"), tokens);
  }

  @Test
  @DisplayName("an eval_count of 0 is still Ollama's count, not the number of pieces")
  void anEvalCountOfZeroIsReported() {
    respond(
        200,
        line("a", false)
            + line("b", false)
            + "{\"message\":{\"role\":\"assistant\",\"content\":\"\"},\"done\":true,"
            + "\"eval_count\":0}\n");
    assertEquals(0, stream(List.of(), null));
    assertEquals(List.of("a", "b"), tokens);
  }

  /** Four turns of four characters: 1 token of text plus 4 of overhead each, 20 in all. */
  private static List<ChatTurn> fourShortTurns() {
    return List.of(
        new ChatTurn("user", "aaaa"),
        new ChatTurn("assistant", "bbbb"),
        new ChatTurn("user", "cccc"),
        new ChatTurn("assistant", "dddd"));
  }

  private int keptOfFour(final int maxTurns, final int numCtx, final int numPredict) {
    return new FastStreamService(localConfig, maxTurns, numCtx, numPredict)
        .trim(fourShortTurns())
        .size();
  }

  @Test
  @DisplayName("the history's budget is num_ctx less num_predict less the system message, exactly")
  void theHistoryBudgetIsExact() {
    // "SYS" is 1 token, so the budget is numCtx - numPredict - 1; the four turns need 20.
    assertAll(
        () -> assertEquals(2, keptOfFour(100, 30, 10), "budget 19 < 20: oldest pair dropped"),
        () -> assertEquals(4, keptOfFour(100, 31, 10), "budget 20 = 20: all kept"),
        () -> assertEquals(2, keptOfFour(100, 15, 10), "budget 4: the last pair always stays"));
  }

  @Test
  @DisplayName("history that would crowd out the answer loses its oldest pairs, never the prompt")
  void trimsHistoryToTheTokenBudget() {
    // num_ctx 8192 - num_predict 2048 - "SYS" (1) leaves ~6143 tokens; each turn is ~1000.
    final String big = "x".repeat(4000);
    final List<ChatTurn> turns = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      turns.add(new ChatTurn(i % 2 == 0 ? "user" : "assistant", big + i));
    }
    final List<ChatTurn> kept = service.trim(turns);
    assertEquals(turns.get(turns.size() - 1), kept.get(kept.size() - 1));
    assertTrue(kept.size() % 2 == 0, "pairs are dropped whole");
    assertTrue(kept.size() <= 6, "kept " + kept.size());
    assertEquals("user", kept.get(0).role());

    // A prompt alone bigger than the budget is still sent.
    final List<ChatTurn> huge = List.of(new ChatTurn("user", "y".repeat(40_000)));
    assertEquals(huge, service.trim(huge));
    assertEquals(0, FastStreamService.estimateTokens(null));
  }

  @Test
  @DisplayName("sends the system message, history, prompt and the fast options")
  void requestShape() {
    respond(200, line("", true));
    service.stream(
        "s",
        List.of(new ChatTurn("user", "earlier"), new ChatTurn("assistant", "reply")),
        "now",
        List.of("aW1n"),
        null,
        tokens::add);
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(matchingJsonPath("$.model", equalTo("qwen-fast")))
            .withRequestBody(matchingJsonPath("$.messages[0].content", equalTo("SYS")))
            .withRequestBody(matchingJsonPath("$.messages[1].content", equalTo("earlier")))
            .withRequestBody(matchingJsonPath("$.messages[3].content", equalTo("now")))
            .withRequestBody(matchingJsonPath("$.messages[3].images[0]", equalTo("aW1n")))
            .withRequestBody(notMatching("(?s).*\"content\":\"reply\",\"images\".*"))
            .withRequestBody(matchingJsonPath("$.think", equalTo("false")))
            .withRequestBody(matchingJsonPath("$.stream", equalTo("true")))
            .withRequestBody(matchingJsonPath("$.options.num_ctx", equalTo("8192")))
            .withRequestBody(matchingJsonPath("$.options.num_predict", equalTo("2048"))));
  }

  @Test
  @DisplayName("the session's summary joins the system message and the turns left out are folded")
  @SuppressWarnings("unchecked")
  void summary() {
    final net.blantz.airouter.memory.ConversationSummaries summaries =
        mock(net.blantz.airouter.memory.ConversationSummaries.class);
    when(summaries.withSummary("SYS", "s")).thenReturn("SYS + summary");
    service.setSummaries(summaries);
    service = new FastStreamService(localConfig, 3, 8192, 2048);
    service.setSummaries(summaries);
    respond(200, line("", true));
    service.stream(
        "s",
        List.of(
            new ChatTurn("user", "old"),
            new ChatTurn("assistant", "older answer"),
            new ChatTurn("system", "skip"),
            new ChatTurn("user", " "),
            new ChatTurn("user", "recent")),
        "now",
        List.of(),
        null,
        tokens::add);
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(matchingJsonPath("$.messages[0].content", equalTo("SYS + summary"))));
    org.mockito.Mockito.verify(summaries)
        .fold(
            org.mockito.ArgumentMatchers.eq("s"),
            org.mockito.ArgumentMatchers.eq(
                List.of(
                    dev.langchain4j.data.message.UserMessage.from("old"),
                    dev.langchain4j.data.message.AiMessage.from("older answer"))));

    // Nothing left out: nothing folded.
    org.mockito.Mockito.clearInvocations(summaries);
    stream(List.of(), null);
    org.mockito.Mockito.verify(summaries, org.mockito.Mockito.never())
        .fold(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyList());
  }

  @Test
  @DisplayName("a stream from another node carries the session's summary too")
  void streamFromJoinsTheSummary() {
    final net.blantz.airouter.memory.ConversationSummaries summaries =
        mock(net.blantz.airouter.memory.ConversationSummaries.class);
    when(summaries.withSummary("SYS", "s")).thenReturn("SYS + summary");
    service.setSummaries(summaries);
    respond(200, line("a", false) + line("", true));
    service.streamFrom(
        new FastStreamService.Target(
            "http://" + LOOPBACK + ":" + ollama.port(), "m", null, "5s", null),
        "s",
        List.of(),
        "hi",
        List.of(),
        tokens::add);
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(matchingJsonPath("$.messages[0].content", equalTo("SYS + summary"))));
  }

  @Test
  @DisplayName("a left-out user turn without text has nothing to fold into the summary")
  void aUserTurnWithoutTextIsNotFolded() {
    final net.blantz.airouter.memory.ConversationSummaries summaries =
        mock(net.blantz.airouter.memory.ConversationSummaries.class);
    when(summaries.withSummary("SYS", "s")).thenReturn("SYS");
    service = new FastStreamService(localConfig, 1, 8192, 100);
    service.setSummaries(summaries);
    respond(200, line("", true));
    service.stream(
        "s",
        List.of(new ChatTurn("user", null), new ChatTurn("assistant", "x")),
        "now",
        List.of(),
        null,
        tokens::add);
    org.mockito.Mockito.verify(summaries)
        .fold(
            org.mockito.ArgumentMatchers.eq("s"),
            org.mockito.ArgumentMatchers.eq(
                List.of(dev.langchain4j.data.message.AiMessage.from("x"))));
  }

  @Test
  @DisplayName("a model override replaces the default; a blank one does not")
  void modelOverride() {
    respond(200, line("", true));
    stream(List.of(), "llama3:8b");
    stream(List.of(), "  ");
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(matchingJsonPath("$.model", equalTo("llama3:8b"))));
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(matchingJsonPath("$.model", equalTo("qwen-fast"))));
  }

  @Test
  @DisplayName("a history longer than max-turns keeps an even tail ending with the prompt")
  void trimsHistory() {
    respond(200, line("", true));
    final List<ChatTurn> history = new ArrayList<>();
    for (int i = 0; i < 34; i++) {
      history.add(new ChatTurn(i % 2 == 0 ? "user" : "assistant", "h" + i));
    }
    // 34 turns + the prompt = 35 > 30: drop 5, bumped to 6 → the oldest kept turn is h6.
    stream(history, null);
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(matchingJsonPath("$.messages[1].content", equalTo("h6")))
            .withRequestBody(notMatching("(?s).*\"content\":\"h0\".*")));
  }

  @Test
  @DisplayName("max-turns drops whole pairs; with no room for history the prompt alone is sent")
  void maxTurnsDropsWholePairs() {
    assertAll(
        () -> assertEquals(2, keptOfFour(2, 10_000, 10)),
        () -> assertEquals(1, keptOfFour(0, 10_000, 10)),
        () ->
            assertEquals(
                1,
                new FastStreamService(localConfig, 0, 10_000, 10)
                    .trim(
                        List.of(
                            new ChatTurn("user", "a"),
                            new ChatTurn("assistant", "b"),
                            new ChatTurn("user", "c")))
                    .size()));
  }

  private List<String> streamLog(final String body) {
    respond(200, body);
    try (LogCapture log = new LogCapture(FastStreamService.class)) {
      stream(List.of(), null);
      return log.lines();
    }
  }

  /** The line a stream logs when it ends. */
  private static String summary(final List<String> lines) {
    return lines.stream().filter(l -> l.startsWith("FastStream ←")).findFirst().orElseThrow();
  }

  @Test
  @DisplayName("the log counts tokens by eval_count when Ollama sends it, else by chunks")
  void theLogSaysWhereTheCountCameFrom() {
    final String done = "{\"message\":{\"content\":\"\"},\"done\":true";
    final List<String> eval = streamLog(line("a", false) + done + ",\"eval_count\":7}\n");
    final List<String> chunks = streamLog(line("a", false) + line("b", false) + done + "}\n");
    final List<String> zero = streamLog(line("a", false) + done + ",\"eval_count\":0}\n");
    assertAll(
        () ->
            assertTrue(
                summary(zero).startsWith("FastStream ← 0 tokens (eval_count), "), summary(zero)),
        () ->
            assertTrue(
                summary(eval).startsWith("FastStream ← 7 tokens (eval_count), "), summary(eval)),
        () ->
            assertTrue(
                summary(chunks).startsWith("FastStream ← 2 tokens (chunks), "), summary(chunks)));
  }

  @Test
  @DisplayName("the log gives the prompt's token count, 0 included, or ? when Ollama sent none")
  void theLogGivesThePromptCount() {
    final String done = "{\"message\":{\"content\":\"\"},\"done\":true,\"eval_count\":1";
    final List<String> zero = streamLog(done + ",\"prompt_eval_count\":0}\n");
    final List<String> some = streamLog(done + ",\"prompt_eval_count\":42}\n");
    final List<String> none = streamLog(done + "}\n");
    assertAll(
        () -> assertTrue(summary(zero).contains(", prompt 0 tokens, in "), summary(zero)),
        () -> assertTrue(summary(some).contains(", prompt 42 tokens, in "), summary(some)),
        () -> assertTrue(summary(none).contains(", prompt ? tokens, in "), summary(none)));
  }

  @Test
  @DisplayName("the log gives the duration in milliseconds")
  void theLogGivesTheDuration() {
    final String line = summary(streamLog(line("a", true)));
    assertTrue(Long.parseLong(line.replaceAll(".* in (\\d+)ms$", "$1")) < 10_000, line);
  }

  @Test
  @DisplayName("a blank line is skipped, not logged as a chunk that failed to parse")
  void aBlankLineIsNotAParseFailure() {
    final List<String> lines = streamLog("\n   \n" + line("good", false) + line("", true));
    assertTrue(lines.stream().noneMatch(l -> l.contains("failed to parse")), lines.toString());
  }

  @Test
  @DisplayName("skips blank lines and malformed chunks")
  void skipsMalformed() {
    respond(200, "\nnot-json\n" + line("good", false) + line("", true));
    assertEquals(1, stream(List.of(), null));
  }

  @Test
  @DisplayName("an error status fails the stream")
  void errorStatus() {
    respond(503, "Service unavailable");
    final IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> stream(List.of(), null));
    assertTrue(e.getMessage().contains("HTTP 503"));
  }

  @Test
  @DisplayName("an in-stream Ollama error fails the stream")
  void inStreamError() {
    respond(200, line("Hi", false) + "{\"error\":\"model unloaded\"}\n");
    final IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> stream(List.of(), null));
    assertTrue(e.getMessage().contains("model unloaded"));
  }

  @Test
  @DisplayName("a disconnected client stops the stream at the next token")
  void disconnectStops() {
    respond(200, line("first", false) + line("second", false) + line("", true));
    final ClientDisconnectedException gone = new ClientDisconnectedException(null);
    final List<String> seen = new ArrayList<>();
    final ClientDisconnectedException thrown =
        assertThrows(
            ClientDisconnectedException.class,
            () ->
                service.stream(
                    "s",
                    List.of(),
                    "hello",
                    List.of(),
                    null,
                    t -> {
                      seen.add(t);
                      throw gone;
                    }));
    assertAll(() -> assertSame(gone, thrown), () -> assertEquals(List.of("first"), seen));
  }

  @Test
  @DisplayName("an unreachable node fails the stream")
  void unreachable() {
    when(localConfig.getDefaultModelUrl()).thenReturn("http://localhost:1");
    final IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> stream(List.of(), null));
    assertTrue(e.getMessage().startsWith("Fast stream failed"));
  }

  @Test
  @DisplayName("an interrupted caller fails the stream and keeps its interrupt flag")
  void interrupted() {
    respond(200, line("", true));
    Thread.currentThread().interrupt();
    try {
      assertThrows(IllegalStateException.class, () -> stream(List.of(), null));
      assertTrue(Thread.interrupted());
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  @DisplayName("timeouts parse '<n>s', anything else is 180 s")
  void timeouts() {
    assertAll(
        () -> assertEquals(30, FastStreamService.timeoutSecs("30s")),
        () -> assertEquals(180, FastStreamService.timeoutSecs("120")),
        () -> assertEquals(180, FastStreamService.timeoutSecs("xs")),
        () -> assertEquals(180, FastStreamService.timeoutSecs(null)));
  }
}
