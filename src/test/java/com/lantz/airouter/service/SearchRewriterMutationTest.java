package com.lantz.airouter.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lantz.airouter.config.LocalConfig;
import com.lantz.airouter.gate.BackgroundChat;
import com.lantz.airouter.gate.NodeGates;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("SearchRewriter (transcript edges, threads, wiring)")
class SearchRewriterMutationTest {

  private static final List<ChatMessage> JAVA =
      List.of(UserMessage.from("What is new in JDK 28?"), AiMessage.from("JDK 28 adds..."));

  @Test
  @DisplayName("a last question other than the message stays in the transcript")
  void lastQuestionKept() {
    assertEquals(
        "User: p\nAssistant: a\nUser: r",
        SearchRewriter.transcript(
            "q", List.of(UserMessage.from("p"), AiMessage.from("a"), UserMessage.from("r"))));
  }

  @Test
  @DisplayName("a user turn that is only injected information is no question")
  void injectedOnly() {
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
  void otherTurnsSkipped() {
    final AiMessage toolCall =
        AiMessage.from(
            ToolExecutionRequest.builder().id("1").name("web_search").arguments("{}").build());
    assertEquals(
        "User: p",
        SearchRewriter.transcript(
            "q", List.of(SystemMessage.from("sys"), UserMessage.from("p"), toolCall)));
  }

  @Test
  @DisplayName("the model runs on a daemon thread")
  void daemonThread() {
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
  @DisplayName("the fast-node rewriter asks through the node gates it is given")
  void nodeGatesUsed() throws Exception {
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
  void callTimeout() throws Exception {
    final LocalConfig cfg = mock(LocalConfig.class);
    when(cfg.getDefaultModelUrl()).thenReturn("http://127.0.0.1:1");
    when(cfg.getDefaultModelName()).thenReturn("fast");
    final SearchRewriter rewriter = new SearchRewriter(cfg, 4096, Duration.ofSeconds(2), 40);
    final java.lang.reflect.Field chat = SearchRewriter.class.getDeclaredField("chat");
    chat.setAccessible(true);
    final Object background = chat.get(rewriter);
    final java.lang.reflect.Field timeout = BackgroundChat.class.getDeclaredField("timeoutMs");
    timeout.setAccessible(true);
    assertEquals(10_000L, timeout.getLong(background));
  }
}
