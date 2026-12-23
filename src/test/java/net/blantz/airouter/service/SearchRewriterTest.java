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
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.blantz.airouter.config.LocalConfig;
import net.blantz.airouter.config.LogCapture;
import net.blantz.airouter.gate.BackgroundChat;
import net.blantz.airouter.gate.NodeGates;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

@DisplayName("SearchRewriter")
class SearchRewriterTest {

  private static final List<ChatMessage> JAVA =
      List.of(UserMessage.from("What is new in JDK 28?"), AiMessage.from("JDK 28 adds..."));

  @Nested
  @DisplayName("accept")
  class Accept {

    @Test
    @DisplayName("keeps one plain line, without a list marker or quotes")
    void keepsQuery() {
      assertAll(
          () ->
              assertEquals("JDK 27 features", SearchRewriter.accept("JDK 27 features", "and 27?")),
          () ->
              assertEquals(
                  "JDK 27 features", SearchRewriter.accept("\n- \"JDK 27 features\"\nmore", "x")),
          () -> assertEquals("JDK 27", SearchRewriter.accept("1. JDK 27", "x")),
          () -> assertEquals("2026 Java news", SearchRewriter.accept("2026 Java news", "x")),
          () ->
              assertEquals(
                  "Query DSL in Spring Data",
                  SearchRewriter.accept("Query DSL in Spring Data", "x")));
    }

    @Test
    @DisplayName("NONE, empty, prefixes, refusals, overlong answers and the message itself: none")
    void rejects() {
      final String typed = "and what about 27?";
      assertAll(
          () -> assertNull(SearchRewriter.accept("NONE", typed)),
          () -> assertNull(SearchRewriter.accept("none.", typed)),
          () -> assertNull(SearchRewriter.accept("  \n ", typed)),
          () -> assertNull(SearchRewriter.accept(null, typed)),
          () -> assertNull(SearchRewriter.accept("Search query: JDK 27", typed)),
          () -> assertNull(SearchRewriter.accept("Document search for JDK 27", typed)),
          () -> assertNull(SearchRewriter.accept("Here is the query: JDK 27", typed)),
          () -> assertNull(SearchRewriter.accept("I can't help with that.", typed)),
          () -> assertNull(SearchRewriter.accept("Sorry, I cannot do that", typed)),
          () -> assertNull(SearchRewriter.accept("x".repeat(121), typed)),
          () -> assertNull(SearchRewriter.accept("And what about 27?", typed)));
    }

    @Test
    @DisplayName("a long message may have a rewrite up to three times its length")
    void lengthCap() {
      final String typed = "y".repeat(50);
      assertAll(
          () -> assertEquals(150, SearchRewriter.accept("x".repeat(150), typed).length()),
          () -> assertNull(SearchRewriter.accept("x".repeat(151), typed)));
    }
  }

  @Nested
  @DisplayName("transcript")
  class Transcript {

    @Test
    @DisplayName(
        "the last three exchanges, answers clipped and without Sources, the message left out")
    void lastExchanges() {
      final List<ChatMessage> history = new ArrayList<>();
      history.add(SystemMessage.from("system"));
      for (int i = 1; i <= 4; i++) {
        history.add(UserMessage.from("q" + i));
        history.add(
            AiMessage.from("a" + i + (i == 4 ? "x".repeat(400) : "") + "\n\n**Sources:** d"));
      }
      history.add(UserMessage.from("latest"));
      final String text = SearchRewriter.transcript("latest", history);
      assertAll(
          () -> assertTrue(text.startsWith("User: q2\nAssistant: a2\nUser: q3"), text),
          () ->
              assertTrue(
                  !text.contains("q1") && !text.contains("Sources") && !text.contains("latest")),
          () -> assertTrue(text.endsWith("Assistant: a4" + "x".repeat(298)), text));
    }

    @Test
    @DisplayName("no earlier question: no transcript")
    void noQuestion() {
      assertAll(
          () -> assertEquals("", SearchRewriter.transcript("q", null)),
          () -> assertEquals("", SearchRewriter.transcript("q", List.of())),
          () -> assertEquals("", SearchRewriter.transcript("q", List.of(UserMessage.from("q")))),
          () -> assertEquals("", SearchRewriter.transcript("q", List.of(AiMessage.from("hello")))));
    }

    @Test
    @DisplayName("a last question other than the message stays in the transcript")
    void earlierLastQuestionStays() {
      assertEquals(
          "User: p\nAssistant: a\nUser: r",
          SearchRewriter.transcript(
              "q", List.of(UserMessage.from("p"), AiMessage.from("a"), UserMessage.from("r"))));
    }

    @Test
    @DisplayName("a user turn that is only injected information is no question")
    void injectedInformationIsNoQuestion() {
      assertEquals(
          "",
          SearchRewriter.transcript(
              "q",
              List.of(
                  UserMessage.from("\n\nAnswer using the following information: facts"),
                  AiMessage.from("a"))));
    }

    @Test
    @DisplayName("system turns and tool-call answers without text are skipped")
    void systemAndToolCallTurnsAreSkipped() {
      final AiMessage toolCall =
          AiMessage.from(
              ToolExecutionRequest.builder().id("1").name("web_search").arguments("{}").build());
      assertEquals(
          "User: p",
          SearchRewriter.transcript(
              "q", List.of(SystemMessage.from("sys"), UserMessage.from("p"), toolCall)));
    }

    @Test
    @DisplayName("an empty answer is left out")
    void emptyAnswer() {
      assertEquals(
          "User: p",
          SearchRewriter.transcript("q", List.of(UserMessage.from("p"), AiMessage.from("  "))));
    }
  }

  @Nested
  @DisplayName("rewrite")
  class Rewrite {

    @Test
    @DisplayName("asks the model with the transcript and the message, once, when first needed")
    void asksOnce() {
      final AtomicInteger calls = new AtomicInteger();
      final AtomicReference<String> seen = new AtomicReference<>();
      final SearchRewriter rewriter =
          new SearchRewriter(
              (system, user) -> {
                calls.incrementAndGet();
                seen.set(user);
                assertEquals(SearchRewriter.SYSTEM, system);
                return "JDK 27 new features";
              },
              5_000);
      final SearchRewrite rewrite = rewriter.rewrite("And what about 27?", JAVA);
      assertEquals(0, calls.get());
      assertEquals("JDK 27 new features", rewrite.query());
      assertEquals("JDK 27 new features", rewrite.query());
      assertAll(
          () -> assertEquals(1, calls.get()),
          () ->
              assertEquals(
                  "Conversation so far:\nUser: What is new in JDK 28?\nAssistant: JDK 28 adds..."
                      + "\n\nLatest message: And what about 27?",
                  seen.get()));
    }

    @Test
    @DisplayName("the log shows the query or the refusal, and how many milliseconds it took")
    void logsWhatCameBack() {
      try (LogCapture log = new LogCapture(SearchRewriter.class)) {
        new SearchRewriter((s, u) -> "JDK 27 features", 5_000).rewrite("and 27?", JAVA).query();
        new SearchRewriter((s, u) -> "NONE\nbecause", 5_000).rewrite("thanks", JAVA).query();
        final List<String> lines = log.lines();
        assertAll(
            () -> assertEquals(2, lines.size()),
            () ->
                assertTrue(
                    lines.get(0).startsWith("Rewrite: 'and 27?' → 'JDK 27 features' ("),
                    lines.get(0)),
            () ->
                assertTrue(
                    lines.get(1).startsWith("Rewrite: 'thanks' → none (NONE) ("), lines.get(1)),
            () ->
                lines.forEach(
                    l ->
                        assertTrue(
                            Long.parseLong(l.replaceAll(".*\\((\\d+) ms\\)$", "$1")) < 5_000, l)));
      }
    }

    @Test
    @DisplayName("the model runs on a daemon thread")
    void runsOnADaemonThread() {
      final AtomicBoolean daemon = new AtomicBoolean();
      final SearchRewriter rewriter =
          new SearchRewriter(
              (system, user) -> {
                daemon.set(Thread.currentThread().isDaemon());
                return "JDK 28 features";
              },
              5_000);
      assertEquals("JDK 28 features", rewriter.rewrite("and 28?", JAVA).query());
      assertTrue(daemon.get());
    }

    @Test
    @DisplayName("without history there is nothing to rewrite")
    void noHistory() {
      final SearchRewriter rewriter = new SearchRewriter((s, u) -> "x", 1_000);
      assertSame(SearchRewrite.NONE, rewriter.rewrite("What is JPA?", List.of()));
    }

    @Test
    @DisplayName("a failing, rejected or slow model gives no rewrite")
    void noAnswer() {
      assertAll(
          () ->
              assertNull(
                  new SearchRewriter(
                          (s, u) -> {
                            throw new IllegalStateException("down");
                          },
                          1_000)
                      .rewrite("and 27?", JAVA)
                      .query()),
          () ->
              assertNull(
                  new SearchRewriter((s, u) -> "NONE", 1_000).rewrite("thanks", JAVA).query()),
          () ->
              assertNull(
                  new SearchRewriter(
                          (s, u) -> {
                            Thread.sleep(2_000);
                            return "late";
                          },
                          50)
                      .rewrite("and 27?", JAVA)
                      .query()));
    }

    @Test
    @DisplayName("on the fast node: one interactive call, temperature 0, the configured cap")
    void fastNode() {
      final WireMockServer ollama =
          new WireMockServer(
              WireMockConfiguration.options().dynamicPort().bindAddress("127.0.0.1"));
      ollama.start();
      try {
        ollama.stubFor(
            post(urlEqualTo("/api/chat"))
                .willReturn(aResponse().withBody("{\"message\":{\"content\":\"JDK 27\"}}")));
        final LocalConfig cfg = mock(LocalConfig.class);
        when(cfg.getDefaultModelUrl()).thenReturn("http://127.0.0.1:" + ollama.port());
        when(cfg.getDefaultModelName()).thenReturn("fast");
        final SearchRewriter rewriter = new SearchRewriter(cfg, 4096, Duration.ofSeconds(5), 40);
        rewriter.setNodeGates(NodeGates.ungated());
        assertEquals("JDK 27", rewriter.rewrite("and 27?", JAVA).query());
        ollama.verify(
            postRequestedFor(urlEqualTo("/api/chat"))
                .withRequestBody(matchingJsonPath("$.model", equalTo("fast")))
                .withRequestBody(matchingJsonPath("$.options.temperature", equalTo("0.0")))
                .withRequestBody(matchingJsonPath("$.options.num_predict", equalTo("40"))));
      } finally {
        ollama.stop();
      }
    }

    @Test
    @DisplayName("the fast-node rewriter asks through the node gates it is given")
    void asksThroughTheNodeGates() throws Exception {
      final LocalConfig cfg = mock(LocalConfig.class);
      when(cfg.getDefaultModelUrl()).thenReturn("http://127.0.0.1:1");
      when(cfg.getDefaultModelName()).thenReturn("fast");
      final NodeGates gates = mock(NodeGates.class);
      when(gates.acquire(anyString(), anyString(), any()))
          .thenThrow(new IllegalStateException("gated"));
      final SearchRewriter rewriter = new SearchRewriter(cfg, 4096, Duration.ofSeconds(5), 40);
      rewriter.setNodeGates(gates);
      assertNull(rewriter.rewrite("and 28?", JAVA).query());
      verify(gates).acquire(anyString(), anyString(), any());
    }

    @Test
    @DisplayName("the fast-node call may take five times the rewrite timeout")
    void theFastNodeCallMayTakeFiveTimesTheTimeout() throws Exception {
      final LocalConfig cfg = mock(LocalConfig.class);
      when(cfg.getDefaultModelUrl()).thenReturn("http://127.0.0.1:1");
      when(cfg.getDefaultModelName()).thenReturn("fast");
      final SearchRewriter rewriter = new SearchRewriter(cfg, 4096, Duration.ofSeconds(2), 40);
      final java.lang.reflect.Field chat = SearchRewriter.class.getDeclaredField("chat");
      chat.setAccessible(true);
      final java.lang.reflect.Field timeout = BackgroundChat.class.getDeclaredField("timeoutMs");
      timeout.setAccessible(true);
      assertEquals(10_000L, timeout.getLong(chat.get(rewriter)));
    }

    @Test
    @DisplayName("the test constructor has no node gates to set")
    void noGates() {
      new SearchRewriter((s, u) -> "x", 1).setNodeGates(NodeGates.ungated());
    }
  }

  @Nested
  @DisplayName("SearchRewrite")
  class Holder {

    @Test
    @DisplayName("NONE never starts and has no query")
    void none() {
      SearchRewrite.NONE.begin();
      assertNull(SearchRewrite.NONE.query());
    }

    @Test
    @DisplayName("an interrupted wait gives no rewrite and keeps the interrupt")
    void interrupted() {
      final SearchRewrite rewrite =
          new SearchRewrite(
              java.util.concurrent.CompletableFuture::new, 5_000, System::currentTimeMillis);
      Thread.currentThread().interrupt();
      assertNull(rewrite.query());
      assertTrue(Thread.interrupted());
    }

    @Test
    @DisplayName("a wait past the deadline doesn't wait at all")
    void pastDeadline() {
      final long[] now = {0};
      final SearchRewrite rewrite =
          new SearchRewrite(java.util.concurrent.CompletableFuture::new, 10, () -> now[0]);
      rewrite.begin();
      now[0] = 1_000;
      assertNull(rewrite.query());
    }
  }
}
