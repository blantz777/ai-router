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
package net.blantz.airouter.memory;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static net.blantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import java.util.List;
import java.util.function.BooleanSupplier;
import net.blantz.airouter.config.LocalConfig;
import net.blantz.airouter.gate.NodeGate;
import net.blantz.airouter.gate.NodeGates;
import net.blantz.airouter.gate.Priority;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The rolling summary against a WireMock Ollama. */
@DisplayName("ConversationSummaries")
class ConversationSummariesTest {

  private static WireMockServer ollama;

  private final LocalConfig localConfig = mock(LocalConfig.class);
  private ConversationSummaries summaries;

  @BeforeAll
  static void start() {
    ollama =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    ollama.start();
  }

  @AfterAll
  static void stopServer() {
    ollama.stop();
  }

  @BeforeEach
  void setUp() {
    ollama.resetAll();
    when(localConfig.getDefaultModelUrl()).thenReturn("http://" + LOOPBACK + ":" + ollama.port());
    when(localConfig.getDefaultModelName()).thenReturn("qwen-fast");
    when(localConfig.getDefaultModelTimeoutMs()).thenReturn(30_000L);
    summaries = new ConversationSummaries(localConfig, 8192, 50, 20, 300);
  }

  @AfterEach
  void tearDown() {
    summaries.stop();
  }

  private static void answer(final String summary) {
    ollama.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody(
                        "{\"message\":{\"role\":\"assistant\",\"content\":\""
                            + summary
                            + "\"},\"done\":true}")));
  }

  private static void await(final BooleanSupplier condition) throws InterruptedException {
    for (int i = 0; i < 200 && !condition.getAsBoolean(); i++) Thread.sleep(25);
    assertTrue(condition.getAsBoolean(), "condition not met in time");
  }

  @Test
  @DisplayName("folds lost turns in the background, once each, and builds on the summary")
  void foldsOnce() throws Exception {
    answer("They talked about Borg.");
    summaries.fold(
        "s", List.of(UserMessage.from("Who are the Borg?"), AiMessage.from("A collective.")));
    await(() -> summaries.summary("s").equals("They talked about Borg."));
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(matchingJsonPath("$.model", equalTo("qwen-fast")))
            .withRequestBody(matchingJsonPath("$.stream", equalTo("false")))
            .withRequestBody(matchingJsonPath("$.options.num_ctx", equalTo("8192")))
            .withRequestBody(containing("at most 50 words"))
            .withRequestBody(containing("(none)"))
            .withRequestBody(containing("User: Who are the Borg?"))
            .withRequestBody(containing("Assistant: A collective.")));

    // The same turns again (a client resends them): nothing to fold.
    summaries.fold("s", List.of(UserMessage.from("Who are the Borg?")));
    // A new turn builds on the summary so far; a long one is cut.
    answer("Borg, then Q.");
    summaries.fold("s", List.of(UserMessage.from("And who is Q, the one from the Continuum?")));
    await(() -> summaries.summary("s").equals("Borg, then Q."));
    ollama.verify(2, postRequestedFor(urlEqualTo("/api/chat")));
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(containing("They talked about Borg."))
            .withRequestBody(containing("User: And who is Q, the on …")));
  }

  @Test
  @DisplayName("skips system, image-only and blank turns, and empty or missing input")
  void skipsWhatIsNotText() throws Exception {
    summaries.fold(null, List.of(UserMessage.from("x")));
    summaries.fold("s", null);
    summaries.fold("s", List.of());
    summaries.fold(
        "s",
        List.of(
            SystemMessage.from("sys"),
            UserMessage.from(ImageContent.from("aW1n", "image/png")),
            AiMessage.from("   ")));
    Thread.sleep(100);
    ollama.verify(0, postRequestedFor(urlEqualTo("/api/chat")));
    assertEquals("", summaries.summary("s"));
    assertEquals("", summaries.summary(null));

    answer("Pictures.");
    summaries.fold(
        "s",
        List.of(
            UserMessage.from(
                List.of(TextContent.from("look"), ImageContent.from("aW1n", "image/png")))));
    await(() -> summaries.summary("s").equals("Pictures."));
  }

  @Test
  @DisplayName("a failed or blank answer forgets the batch, so the next drop tries again")
  void failureRetriesLater() throws Exception {
    ollama.stubFor(post(urlEqualTo("/api/chat")).willReturn(aResponse().withStatus(500)));
    summaries.fold("s", List.of(UserMessage.from("hello")));
    await(() -> ollama.findAll(postRequestedFor(urlEqualTo("/api/chat"))).size() == 1);
    Thread.sleep(100);
    assertEquals("", summaries.summary("s"));

    answer("");
    summaries.fold("s", List.of(UserMessage.from("hello")));
    await(() -> ollama.findAll(postRequestedFor(urlEqualTo("/api/chat"))).size() == 2);
    Thread.sleep(100);

    answer("Greeted.");
    summaries.fold("s", List.of(UserMessage.from("hello")));
    await(() -> summaries.summary("s").equals("Greeted."));
  }

  @Test
  @DisplayName("withSummary and withoutSummary add and remove it from a system message")
  void systemMessage() throws Exception {
    assertEquals("SYS", summaries.withSummary("SYS", "s"));
    answer("Earlier.");
    summaries.fold("s", List.of(UserMessage.from("hi")));
    await(() -> !summaries.summary("s").isEmpty());

    final String with = summaries.withSummary("SYS", "s");
    assertEquals("SYS\n\n" + ConversationSummaries.MARKER + "Earlier.", with);
    assertEquals(ConversationSummaries.MARKER + "Earlier.", summaries.withSummary(null, "s"));
    assertEquals(ConversationSummaries.MARKER + "Earlier.", summaries.withSummary(" ", "s"));
    assertEquals("SYS", ConversationSummaries.withoutSummary(with));
    assertEquals("SYS", ConversationSummaries.withoutSummary("SYS"));
    assertNull(ConversationSummaries.withoutSummary(ConversationSummaries.MARKER + "Earlier."));
    assertNull(ConversationSummaries.withoutSummary(null));
  }

  @Test
  @DisplayName("a session's summary goes with its memory, and a forgotten session's work stops")
  void forget() throws Exception {
    final SessionMemoryStore store = new SessionMemoryStore(30);
    summaries.setSessionMemoryStore(store);
    answer("Earlier.");
    summaries.fold("s", List.of(UserMessage.from("hi")));
    await(() -> !summaries.summary("s").isEmpty());
    store.deleteMessages("s");
    assertEquals("", summaries.summary("s"));
    summaries.forget(null);

    // Forgotten while its call runs: the answer is dropped.
    ollama.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(
                aResponse().withFixedDelay(300).withBody("{\"message\":{\"content\":\"Late.\"}}")));
    final int before = ollama.findAll(postRequestedFor(urlEqualTo("/api/chat"))).size();
    summaries.fold("t", List.of(UserMessage.from("one")));
    await(() -> ollama.findAll(postRequestedFor(urlEqualTo("/api/chat"))).size() > before);
    summaries.fold("t", List.of(UserMessage.from("two")));
    summaries.forget("t");
    Thread.sleep(500);
    // "two" was never asked about.
    assertEquals(before + 1, ollama.findAll(postRequestedFor(urlEqualTo("/api/chat"))).size());
    assertEquals("", summaries.summary("t"));
  }

  @Test
  @DisplayName("waits in the fast node's gate at background priority")
  void gated() throws Exception {
    final NodeGates gates = mock(NodeGates.class);
    when(gates.acquire(anyString(), eq("qwen-fast"), eq(Priority.BACKGROUND)))
        .thenReturn(mock(NodeGate.Permit.class));
    summaries.setNodeGates(gates);
    answer("Gated.");
    summaries.fold("s", List.of(UserMessage.from("hi")));
    await(() -> summaries.summary("s").equals("Gated."));
    org.mockito.Mockito.verify(gates)
        .acquire(anyString(), eq("qwen-fast"), eq(Priority.BACKGROUND));
  }

  @Test
  @DisplayName("an interrupted call or a stopped executor folds nothing")
  void stopped() throws Exception {
    final NodeGates gates = mock(NodeGates.class);
    when(gates.acquire(anyString(), any(), any())).thenThrow(new InterruptedException("stop"));
    summaries.setNodeGates(gates);
    summaries.fold("s", List.of(UserMessage.from("hi")));
    Thread.sleep(200);
    assertEquals("", summaries.summary("s"));

    // After the interrupt the session can fold again.
    summaries.setNodeGates(NodeGates.ungated());
    answer("Again.");
    summaries.fold("s", List.of(UserMessage.from("more")));
    await(() -> summaries.summary("s").equals("Again."));

    summaries.stop();
    summaries.fold("u", List.of(UserMessage.from("late")));
    assertEquals("", summaries.summary("u"));
  }

  @Test
  @DisplayName("withoutSummary cuts a summary that follows an empty system text")
  void withoutSummaryAtStart() {
    assertEquals(
        "", ConversationSummaries.withoutSummary("\n\n" + ConversationSummaries.MARKER + "x"));
  }

  @Test
  @DisplayName("a turn of exactly max-turn-chars is not cut; a tool-call-only turn is skipped")
  void turnAtLimit() throws Exception {
    answer("Counted.");
    final AiMessage toolOnly =
        AiMessage.from(
            List.of(
                dev.langchain4j.agent.tool.ToolExecutionRequest.builder()
                    .id("1")
                    .name("web")
                    .arguments("{}")
                    .build()));
    summaries.fold("s", List.of(toolOnly, UserMessage.from("12345678901234567890")));
    await(() -> summaries.summary("s").equals("Counted."));
    final String body =
        ollama.findAll(postRequestedFor(urlEqualTo("/api/chat"))).get(0).getBodyAsString();
    assertTrue(body.contains("User: 12345678901234567890"), body);
    assertTrue(!body.contains("\u2026"), body);
    assertTrue(!body.contains("Assistant:"), body);
  }

  @Test
  @DisplayName("the summary thread is a daemon")
  void daemonThread() throws Exception {
    final java.util.Set<Thread> before = Thread.getAllStackTraces().keySet();
    answer("Done.");
    summaries.fold("s", List.of(UserMessage.from("hi")));
    await(() -> summaries.summary("s").equals("Done."));
    final List<Thread> started =
        Thread.getAllStackTraces().keySet().stream()
            .filter(t -> !before.contains(t))
            .filter(t -> t.getName().equals("conversation-summary"))
            .toList();
    assertEquals(1, started.size());
    assertTrue(started.get(0).isDaemon());
  }

  /** Gates whose first acquire waits for {@code release}, then throws or lets the call through. */
  private NodeGates firstCallWaits(
      final java.util.concurrent.CountDownLatch entered,
      final java.util.concurrent.CountDownLatch release,
      final boolean interrupt,
      final java.util.concurrent.atomic.AtomicInteger calls)
      throws Exception {
    final NodeGates gates = mock(NodeGates.class);
    when(gates.acquire(anyString(), any(), any()))
        .thenAnswer(
            inv -> {
              if (calls.incrementAndGet() == 1) {
                entered.countDown();
                release.await();
                if (interrupt) throw new InterruptedException("stop");
              }
              return mock(NodeGate.Permit.class);
            });
    return gates;
  }

  @Test
  @DisplayName("an interrupted call stops the session's work; turns that came meanwhile wait")
  void interruptStopsDrain() throws Exception {
    final java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
    final java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
    final java.util.concurrent.atomic.AtomicInteger calls =
        new java.util.concurrent.atomic.AtomicInteger();
    summaries.setNodeGates(firstCallWaits(entered, release, true, calls));
    answer("Folded.");
    summaries.fold("s", List.of(UserMessage.from("one")));
    assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
    summaries.fold("s", List.of(UserMessage.from("two")));
    release.countDown();
    Thread.sleep(300);
    assertEquals(1, calls.get());
    assertEquals("", summaries.summary("s"));
  }

  @Test
  @DisplayName("turns that came during a call are folded right after it")
  void drainsLaterBatches() throws Exception {
    final java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
    final java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
    final java.util.concurrent.atomic.AtomicInteger calls =
        new java.util.concurrent.atomic.AtomicInteger();
    summaries.setNodeGates(firstCallWaits(entered, release, false, calls));
    answer("Folded.");
    summaries.fold("s", List.of(UserMessage.from("one")));
    assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
    summaries.fold("s", List.of(UserMessage.from("two")));
    release.countDown();
    await(() -> calls.get() == 2);
    await(() -> ollama.findAll(postRequestedFor(urlEqualTo("/api/chat"))).size() == 2);
  }
}
