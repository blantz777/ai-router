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

import static org.junit.jupiter.api.Assertions.*;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.*;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.memory.chat.TokenWindowChatMemory;
import dev.langchain4j.model.TokenCountEstimator;
import java.lang.reflect.Constructor;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

@DisplayName("ChatMemoryConfig")
class ChatMemoryConfigTest {

  private ChatMemoryConfig config;
  private SessionMemoryStore store;

  @BeforeEach
  void setUp() {
    config = new ChatMemoryConfig();
    ReflectionTestUtils.setField(config, "plannerTokenLimit", 6144);
    ReflectionTestUtils.setField(config, "coderTokenLimit", 6144);
    ReflectionTestUtils.setField(config, "defaultTokenLimit", 4096);
    ReflectionTestUtils.setField(config, "criticTokenLimit", 3072);
    ReflectionTestUtils.setField(config, "fastMessageLimit", 6);
    store = new SessionMemoryStore(30);
  }

  @Test
  @DisplayName("the shared windows read and fold the rolling summary when it is on")
  @SuppressWarnings("unchecked")
  void sharedWindowsUseTheSummary() {
    final ConversationSummaries summaries = org.mockito.Mockito.mock(ConversationSummaries.class);
    org.mockito.Mockito.when(summaries.summary("s")).thenReturn("Earlier.");
    org.mockito.Mockito.when(summaries.withSummary(null, "s")).thenReturn("SUMMARY");
    final org.springframework.beans.factory.ObjectProvider<ConversationSummaries> provider =
        org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
    org.mockito.Mockito.when(provider.getIfAvailable()).thenReturn(summaries);
    config.setSummaries(provider);
    store.updateMessages("s", List.of(UserMessage.from("q")));
    for (ChatMemoryProvider p :
        List.of(
            config.plannerMemoryProvider(store),
            config.coderMemoryProvider(store),
            config.ragMemoryProvider(store),
            config.strongMemoryProvider(store),
            config.fastMemoryProvider(store))) {
      assertEquals(SystemMessage.from("SUMMARY"), p.get("s").messages().get(0));
    }
    // The critics run on their own ids, without it.
    assertEquals(
        UserMessage.from("q"), config.critic1MemoryProvider(store).get("s").messages().get(0));

    org.mockito.Mockito.when(provider.getIfAvailable()).thenReturn(null);
    assertEquals(UserMessage.from("q"), config.ragMemoryProvider(store).get("s").messages().get(0));
  }

  @Test
  @DisplayName("plannerMemoryProvider creates a TokenWindowChatMemory per session")
  void plannerMemoryProvider() {
    ChatMemoryProvider provider = config.plannerMemoryProvider(store);
    assertAll(
        () -> assertNotNull(provider),
        () -> assertInstanceOf(TokenWindowChatMemory.class, provider.get("session-1")));
  }

  @Test
  @DisplayName("coderMemoryProvider creates a TokenWindowChatMemory per session")
  void coderMemoryProvider() {
    ChatMemoryProvider provider = config.coderMemoryProvider(store);
    assertAll(
        () -> assertNotNull(provider),
        () -> assertInstanceOf(TokenWindowChatMemory.class, provider.get("session-2")));
  }

  @Test
  @DisplayName("critic1MemoryProvider creates a TokenWindowChatMemory per session")
  void critic1MemoryProvider() {
    ChatMemoryProvider provider = config.critic1MemoryProvider(store);
    assertAll(
        () -> assertNotNull(provider),
        () -> assertInstanceOf(TokenWindowChatMemory.class, provider.get("session-3")));
  }

  @Test
  @DisplayName("critic2MemoryProvider creates a TokenWindowChatMemory per session")
  void critic2MemoryProvider() {
    ChatMemoryProvider provider = config.critic2MemoryProvider(store);
    assertAll(
        () -> assertNotNull(provider),
        () -> assertInstanceOf(TokenWindowChatMemory.class, provider.get("session-4")));
  }

  @Test
  @DisplayName("ragMemoryProvider creates a TokenWindowChatMemory per session")
  void ragMemoryProvider() {
    ChatMemoryProvider provider = config.ragMemoryProvider(store);
    assertAll(
        () -> assertNotNull(provider),
        () -> assertInstanceOf(TokenWindowChatMemory.class, provider.get("session-5")));
  }

  @Test
  @DisplayName("fastMemoryProvider creates a MessageWindowChatMemory per session")
  void fastMemoryProvider() {
    ChatMemoryProvider provider = config.fastMemoryProvider(store);
    assertAll(
        () -> assertNotNull(provider),
        () -> assertInstanceOf(MessageWindowChatMemory.class, provider.get("session-6")));
  }

  @Test
  @DisplayName("strongMemoryProvider creates a TokenWindowChatMemory per session")
  void strongMemoryProvider() {
    ChatMemoryProvider provider = config.strongMemoryProvider(store);
    assertAll(
        () -> assertNotNull(provider),
        () -> assertInstanceOf(TokenWindowChatMemory.class, provider.get("session-7")));
  }

  @Test
  @DisplayName("memory providers return independent memories per session id")
  void independentSessionMemories() {
    ChatMemoryProvider provider = config.plannerMemoryProvider(store);
    var mem1 = provider.get("session-a");
    var mem2 = provider.get("session-b");
    assertNotSame(mem1, mem2);
  }

  // ── SimpleTokenizer ──────────────────────────────────────────────────────

  private TokenCountEstimator tokenizer() throws Exception {
    Class<?> cls = Class.forName("net.blantz.airouter.memory.ChatMemoryConfig$SimpleTokenizer");
    Constructor<?> ctor = cls.getDeclaredConstructor();
    ctor.setAccessible(true);
    return (TokenCountEstimator) ctor.newInstance();
  }

  @Nested
  @DisplayName("SimpleTokenizer")
  class SimpleTokenizerTests {

    @Test
    @DisplayName("estimateTokenCountInText: null returns 0")
    void textNull() throws Exception {
      assertEquals(0, tokenizer().estimateTokenCountInText(null));
    }

    @Test
    @DisplayName("estimateTokenCountInText: short text returns at least 1")
    void textShort() throws Exception {
      assertEquals(1, tokenizer().estimateTokenCountInText("Hi"));
    }

    @Test
    @DisplayName("estimateTokenCountInText: 8-char text returns 2")
    void textEight() throws Exception {
      assertEquals(2, tokenizer().estimateTokenCountInText("12345678"));
    }

    @Test
    @DisplayName("estimateTokenCountInMessage: SystemMessage")
    void messageSystem() throws Exception {
      int count = tokenizer().estimateTokenCountInMessage(SystemMessage.from("1234"));
      assertEquals(1, count);
    }

    @Test
    @DisplayName("estimateTokenCountInMessage: UserMessage")
    void messageUser() throws Exception {
      int count = tokenizer().estimateTokenCountInMessage(UserMessage.from("12345678"));
      assertEquals(2, count);
    }

    @Test
    @DisplayName("estimateTokenCountInMessage: AiMessage with text")
    void messageAi() throws Exception {
      int count = tokenizer().estimateTokenCountInMessage(AiMessage.from("1234"));
      assertEquals(1, count);
    }

    @Test
    @DisplayName(
        "estimateTokenCountInMessage: AiMessage with null text falls back to empty string (returns 1 minimum)")
    void messageAiNullText() throws Exception {
      AiMessage msg =
          AiMessage.from(
              List.of(ToolExecutionRequest.builder().id("x").name("fn").arguments("{}").build()));
      int count = tokenizer().estimateTokenCountInMessage(msg);
      assertEquals(1, count);
    }

    @Test
    @DisplayName("a tool call's arguments are counted, not 0 (Ai-router#21)")
    void messageAiToolArguments() throws Exception {
      AiMessage msg =
          AiMessage.from(
              List.of(
                  ToolExecutionRequest.builder()
                      .id("x")
                      .name("fetch_page")
                      .arguments("{\"url\":\"https://example.com/a/long/path\"}")
                      .build()));
      assertEquals(12, tokenizer().estimateTokenCountInMessage(msg));
    }

    @Test
    @DisplayName("a user message with an image counts its text parts instead of throwing")
    void messageUserWithImage() throws Exception {
      UserMessage msg =
          UserMessage.from(
              dev.langchain4j.data.message.TextContent.from("12345678"),
              dev.langchain4j.data.message.ImageContent.from("https://example.com/a.png"),
              dev.langchain4j.data.message.TextContent.from("1234567"));
      assertEquals(4, tokenizer().estimateTokenCountInMessage(msg));
    }

    @Test
    @DisplayName("estimateTokenCountInMessage: ToolExecutionResultMessage")
    void messageToolResult() throws Exception {
      ToolExecutionResultMessage msg =
          ToolExecutionResultMessage.from(
              ToolExecutionRequest.builder().id("y").name("fn").arguments("{}").build(), "1234");
      int count = tokenizer().estimateTokenCountInMessage(msg);
      assertEquals(1, count);
    }

    @Test
    @DisplayName(
        "estimateTokenCountInMessage: an unrecognised message type falls through to toString (default branch)")
    void messageDefaultBranch() throws Exception {
      // CustomMessage is none of System/User/Ai/ToolExecutionResult, so the switch hits default ->
      // message.toString().
      CustomMessage msg = CustomMessage.from(java.util.Map.of("k", "v"));
      int count = tokenizer().estimateTokenCountInMessage(msg);
      // toString() of a CustomMessage is non-empty, so the estimate is at least 1.
      assertTrue(count >= 1);
    }

    @Test
    @DisplayName("estimateTokenCountInMessages: sums individual messages")
    void messages() throws Exception {
      List<ChatMessage> msgs =
          List.of(
              SystemMessage.from("1234"), // 1
              UserMessage.from("12345678") // 2
              );
      int count = tokenizer().estimateTokenCountInMessages(msgs);
      assertEquals(3, count);
    }
  }

  @Test
  @DisplayName("an assistant message counts its text and its tool calls")
  void aiTextAndToolCalls() throws Exception {
    final AiMessage both =
        AiMessage.from(
            "12345678",
            List.of(ToolExecutionRequest.builder().id("x").name("fn").arguments("{}").build()));
    assertAll(
        () -> assertEquals(2, tokenizer().estimateTokenCountInMessage(AiMessage.from("12345678"))),
        () -> assertEquals(3, tokenizer().estimateTokenCountInMessage(both)));
  }
}
