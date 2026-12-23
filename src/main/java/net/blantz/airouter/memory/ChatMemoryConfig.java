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

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.memory.chat.TokenWindowChatMemory;
import dev.langchain4j.model.TokenCountEstimator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring configuration that creates one {@link ChatMemoryProvider} bean per agent.
 *
 * <p>Each provider is a lambda that, given a session ID, constructs a per-session chat memory
 * window backed by the shared {@link SessionMemoryStore}. The agents use the bean by name (e.g.
 * {@code "plannerMemoryProvider"}) through {@code @Qualifier} in {@link
 * net.blantz.airouter.wiring.AgentBeans} and {@code ClusterConfig}.
 *
 * <p>Memory strategy by agent:
 *
 * <ul>
 *   <li><strong>Planner, Coder, RAG, Strong</strong> — {@code TokenWindowChatMemory} at 8 192
 *       tokens ({@code memory.token-limit.planner} / {@code .coder} / {@code .default})
 *   <li><strong>Critic1, Critic2</strong> — {@code TokenWindowChatMemory} at 3 072 tokens ({@code
 *       memory.token-limit.critic}), on their own memory ids ({@code sid:c1}, {@code sid:c2})
 *   <li><strong>Fast</strong> — {@code MessageWindowChatMemory} at 40 messages ({@code
 *       memory.message-limit.fast}); responses are short so a token window is unnecessary overhead
 * </ul>
 *
 * <p>The agents that use the conversation's own session id all read and write one shared list in
 * {@link SessionMemoryStore}, and a token window trims that shared list when it overflows. So the
 * shared windows must fit the smallest model that reads the conversation (the 16 384-token
 * fast/RAG, planner and coder models, which run with {@code truncate(false)}) with room left for
 * the system prompt, retrieved chunks and the reply — hence 8 192, not the model's full window.
 *
 * <p>The shared windows read the session's rolling summary of the turns they dropped in their
 * system message and hand the turns they drop to it ({@link ConversationSummaries}, {@link
 * SummarizingMemoryStore}; Ai-router#21).
 *
 * <p>Token estimation is handled by a local {@code SimpleTokenizer} (1 token ≈ 4 characters)
 * because no client-side BPE tokenizer is available for the Ollama models used here.
 */
@Configuration
public class ChatMemoryConfig {

  /** Required by Spring for {@code @Value} injection. */
  public ChatMemoryConfig() {}

  @Value("${memory.token-limit.planner:8192}")
  private int plannerTokenLimit;

  @Value("${memory.token-limit.coder:8192}")
  private int coderTokenLimit;

  @Value("${memory.token-limit.default:8192}")
  private int defaultTokenLimit;

  @Value("${memory.token-limit.critic:3072}")
  private int criticTokenLimit;

  @Value("${memory.message-limit.fast:40}")
  private int fastMessageLimit;

  /**
   * The rolling summary of dropped turns, looked up when a window is built (not at startup: the
   * summaries need {@code LocalConfig}, whose configuration needs these providers); empty when it
   * is off.
   */
  private org.springframework.beans.factory.ObjectProvider<ConversationSummaries> summaries;

  /**
   * Adds the rolling summary to the shared windows (not the critics', which run on their own ids).
   *
   * @param summaries the summaries, if any
   */
  @org.springframework.beans.factory.annotation.Autowired
  void setSummaries(
      final org.springframework.beans.factory.ObjectProvider<ConversationSummaries> summaries) {
    this.summaries = summaries;
  }

  /** The store the shared windows use: with the rolling summary when it is on. */
  private dev.langchain4j.store.memory.chat.ChatMemoryStore shared(final SessionMemoryStore store) {
    final ConversationSummaries s = summaries == null ? null : summaries.getIfAvailable();
    return s == null ? store : new SummarizingMemoryStore(store, s);
  }

  /**
   * Per-session memory provider for {@link net.blantz.airouter.agents.PlannerAgent}.
   *
   * <p>Uses a {@code TokenWindowChatMemory} bounded by {@code memory.token-limit.planner} (default:
   * 8 192 tokens). {@link net.blantz.airouter.wiring.AgentBeans#plannerAgent} takes it by the name
   * {@code "plannerMemoryProvider"}.
   *
   * @param store the shared backing store for all session memories
   * @return a provider that constructs a new memory window per session ID
   */
  @Bean
  public ChatMemoryProvider plannerMemoryProvider(final SessionMemoryStore store) {
    return sessionId ->
        TokenWindowChatMemory.builder()
            .id(sessionId)
            .maxTokens(plannerTokenLimit, new SimpleTokenizer())
            .chatMemoryStore(shared(store))
            .build();
  }

  /**
   * Per-session memory provider for {@link net.blantz.airouter.agents.CoderAgent}.
   *
   * <p>Uses a {@code TokenWindowChatMemory} bounded by {@code memory.token-limit.coder} (default: 8
   * 192 tokens).
   *
   * @param store the shared backing store for all session memories
   * @return a provider that constructs a new memory window per session ID
   */
  @Bean
  public ChatMemoryProvider coderMemoryProvider(final SessionMemoryStore store) {
    return sessionId ->
        TokenWindowChatMemory.builder()
            .id(sessionId)
            .maxTokens(coderTokenLimit, new SimpleTokenizer())
            .chatMemoryStore(shared(store))
            .build();
  }

  /**
   * Per-session memory provider for {@link net.blantz.airouter.agents.Critic1Agent}.
   *
   * <p>Uses a {@code TokenWindowChatMemory} bounded by {@code memory.token-limit.critic} (default:
   * 3 072 tokens).
   *
   * @param store the shared backing store for all session memories
   * @return a provider that constructs a new memory window per session ID
   */
  @Bean
  public ChatMemoryProvider critic1MemoryProvider(final SessionMemoryStore store) {
    return sessionId ->
        TokenWindowChatMemory.builder()
            .id(sessionId)
            .maxTokens(criticTokenLimit, new SimpleTokenizer())
            .chatMemoryStore(store)
            .build();
  }

  /**
   * Per-session memory provider for {@link net.blantz.airouter.agents.Critic2Agent}.
   *
   * <p>Uses a {@code TokenWindowChatMemory} bounded by {@code memory.token-limit.critic} (default:
   * 3 072 tokens).
   *
   * @param store the shared backing store for all session memories
   * @return a provider that constructs a new memory window per session ID
   */
  @Bean
  public ChatMemoryProvider critic2MemoryProvider(final SessionMemoryStore store) {
    return sessionId ->
        TokenWindowChatMemory.builder()
            .id(sessionId)
            .maxTokens(criticTokenLimit, new SimpleTokenizer())
            .chatMemoryStore(store)
            .build();
  }

  /**
   * Per-session memory provider for {@link net.blantz.airouter.agents.RagAgent}.
   *
   * <p>Uses a {@code TokenWindowChatMemory} bounded by {@code memory.token-limit.default} (default:
   * 8 192 tokens).
   *
   * @param store the shared backing store for all session memories
   * @return a provider that constructs a new memory window per session ID
   */
  @Bean
  public ChatMemoryProvider ragMemoryProvider(final SessionMemoryStore store) {
    return sessionId ->
        TokenWindowChatMemory.builder()
            .id(sessionId)
            .maxTokens(defaultTokenLimit, new SimpleTokenizer())
            .chatMemoryStore(shared(store))
            .build();
  }

  /**
   * Per-session memory provider for {@link net.blantz.airouter.agents.StrongAgent}.
   *
   * <p>Uses a {@code TokenWindowChatMemory} bounded by {@code memory.token-limit.default} (default:
   * 8 192 tokens). Strong prompts tend to be long and multi-turn, so a generous token window is
   * appropriate.
   *
   * @param store the shared backing store for all session memories
   * @return a provider that constructs a new memory window per session ID
   */
  @Bean
  public ChatMemoryProvider strongMemoryProvider(final SessionMemoryStore store) {
    return sessionId ->
        TokenWindowChatMemory.builder()
            .id(sessionId)
            .maxTokens(defaultTokenLimit, new SimpleTokenizer())
            .chatMemoryStore(shared(store))
            .build();
  }

  /**
   * Per-session memory provider for {@link net.blantz.airouter.agents.FastAgent}.
   *
   * <p>Uses a {@code MessageWindowChatMemory} capped at {@code memory.message-limit.fast} messages
   * (default 40). Fast-agent responses are typically short and conversational, so a message window
   * is sufficient and avoids the overhead of token counting.
   *
   * @param store the shared backing store for all session memories
   * @return a provider that constructs a new message window per session ID
   */
  @Bean
  public ChatMemoryProvider fastMemoryProvider(final SessionMemoryStore store) {
    return sessionId ->
        MessageWindowChatMemory.builder()
            .id(sessionId)
            .maxMessages(fastMessageLimit)
            .chatMemoryStore(shared(store))
            .build();
  }

  /**
   * Approximate tokenizer: 1 token ≈ 4 characters. A proper BPE tokenizer is not available
   * client-side for Ollama models; this conservative estimate keeps us well within context limits.
   */
  private static final class SimpleTokenizer implements TokenCountEstimator {
    @Override
    public int estimateTokenCountInText(final String text) {
      return text == null ? 0 : Math.max(1, text.length() / 4);
    }

    @Override
    public int estimateTokenCountInMessage(final ChatMessage message) {
      // ChatMessage.text() is deprecated and marked for removal.
      // Dispatch to each concrete subtype's own non-deprecated text() method.
      // AiMessage.text() can be null for tool-use-only responses; guard accordingly.
      final String text =
          switch (message) {
            case SystemMessage sysMsg -> sysMsg.text();
            // Every text part: singleText() throws on a message with an image (Ai-router#21).
            case UserMessage userMsg ->
                userMsg.contents().stream()
                    .filter(dev.langchain4j.data.message.TextContent.class::isInstance)
                    .map(c -> ((dev.langchain4j.data.message.TextContent) c).text())
                    .collect(java.util.stream.Collectors.joining("\n"));
            // A tool call's arguments are tokens too, not 0.
            case AiMessage aiMsg ->
                (aiMsg.text() != null ? aiMsg.text() : "")
                    + (aiMsg.hasToolExecutionRequests()
                        ? aiMsg.toolExecutionRequests().stream()
                            .map(r -> r.name() + r.arguments())
                            .collect(java.util.stream.Collectors.joining())
                        : "");
            case ToolExecutionResultMessage resultMsg -> resultMsg.text();
            default -> message.toString();
          };
      return estimateTokenCountInText(text);
    }

    @Override
    public int estimateTokenCountInMessages(final Iterable<ChatMessage> messages) {
      int total = 0;
      for (final ChatMessage m : messages) total += estimateTokenCountInMessage(m);
      return total;
    }
  }
}
