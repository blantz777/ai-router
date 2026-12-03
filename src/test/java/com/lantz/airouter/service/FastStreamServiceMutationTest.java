package com.lantz.airouter.service;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.lantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.lantz.airouter.config.LocalConfig;
import com.lantz.airouter.memory.ConversationSummaries;
import com.lantz.protocol.backend.ChatTurn;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("FastStreamService budget and edge cases")
class FastStreamServiceMutationTest {

  private static WireMockServer ollama;

  private final LocalConfig localConfig = mock(LocalConfig.class);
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
    when(localConfig.getDefaultModelUrl()).thenReturn(url());
    when(localConfig.getDefaultModelName()).thenReturn("qwen-fast");
    when(localConfig.getDefaultModelTimeout()).thenReturn("30s");
    when(localConfig.getSystemMessage()).thenReturn("SYS");
  }

  private static String url() {
    return "http://" + LOOPBACK + ":" + ollama.port();
  }

  private void respond(final String body) {
    ollama.stubFor(post(urlEqualTo("/api/chat")).willReturn(aResponse().withBody(body)));
  }

  /** Four turns of four characters: 1 token of text plus 4 of overhead each, 20 in all. */
  private static List<ChatTurn> four() {
    return List.of(
        new ChatTurn("user", "aaaa"),
        new ChatTurn("assistant", "bbbb"),
        new ChatTurn("user", "cccc"),
        new ChatTurn("assistant", "dddd"));
  }

  private int kept(final int maxTurns, final int numCtx, final int numPredict) {
    return new FastStreamService(localConfig, maxTurns, numCtx, numPredict).trim(four()).size();
  }

  @Test
  @DisplayName("the token budget is num_ctx less num_predict less the system message, exactly")
  void budgetBoundaries() {
    // "SYS" is 1 token: budget = numCtx - numPredict - 1.
    assertAll(
        () -> assertEquals(2, kept(100, 30, 10), "budget 19 < 20: oldest pair dropped"),
        () -> assertEquals(4, kept(100, 31, 10), "budget 20 = 20: all kept"),
        () -> assertEquals(2, kept(100, 15, 10), "budget 4: the last pair is never dropped"));
  }

  @Test
  @DisplayName("an even drop from max-turns stays even; dropping everything keeps the prompt")
  void maxTurnsDrops() {
    assertAll(
        () -> assertEquals(2, kept(2, 10_000, 10)),
        () -> assertEquals(1, kept(0, 10_000, 10)),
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

  @Test
  @DisplayName("streamFrom joins the session summary; an eval_count of 0 is still Ollama's count")
  void streamFromWithSummary() {
    final ConversationSummaries summaries = mock(ConversationSummaries.class);
    when(summaries.withSummary("SYS", "s")).thenReturn("SYS + summary");
    final FastStreamService service = new FastStreamService(localConfig, 30, 8192, 100);
    service.setSummaries(summaries);
    respond(
        "{\"message\":{\"content\":\"a\"},\"done\":false}\n"
            + "{\"message\":{\"content\":\"b\"},\"done\":false}\n"
            + "{\"message\":{\"content\":\"\"},\"done\":true,\"eval_count\":0}\n");
    final int count =
        service.streamFrom(
            new FastStreamService.Target(url(), "m", null, "5s", null),
            "s",
            List.of(),
            "hi",
            List.of(),
            tokens::add);
    assertEquals(0, count);
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(matchingJsonPath("$.messages[0].content", equalTo("SYS + summary"))));
  }

  @Test
  @DisplayName("a folded user turn without text is left out of the summary")
  @SuppressWarnings("unchecked")
  void foldSkipsNullText() {
    final ConversationSummaries summaries = mock(ConversationSummaries.class);
    when(summaries.withSummary("SYS", "s")).thenReturn("SYS");
    final FastStreamService service = new FastStreamService(localConfig, 1, 8192, 100);
    service.setSummaries(summaries);
    respond("{\"message\":{\"content\":\"\"},\"done\":true}\n");
    service.stream(
        "s",
        List.of(new ChatTurn("user", null), new ChatTurn("assistant", "x")),
        "now",
        List.of(),
        null,
        tokens::add);
    verify(summaries).fold(eq("s"), eq(List.of(dev.langchain4j.data.message.AiMessage.from("x"))));
  }
}
