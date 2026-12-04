package com.lantz.airouter.wiring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import dev.langchain4j.memory.chat.ChatMemoryProvider;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import org.junit.jupiter.api.Test;

class AgentBeansTest {

  private final AgentBeans beans = new AgentBeans();
  private final ChatModel model = mock(ChatModel.class);
  private final StreamingChatModel streaming = mock(StreamingChatModel.class);
  private final ChatMemoryProvider memory = mock(ChatMemoryProvider.class);
  private final ContentRetriever retriever = mock(ContentRetriever.class);

  @Test
  void buildsEveryAgent() {
    assertThat(beans.fastAgent(model, memory)).isNotNull();
    assertThat(beans.ragAgent(model, streaming, memory, retriever)).isNotNull();
    assertThat(beans.plannerAgent(model, streaming, memory, retriever)).isNotNull();
    assertThat(beans.coderAgent(streaming, memory, retriever)).isNotNull();
    assertThat(beans.critic1Agent(model, streaming, memory)).isNotNull();
    assertThat(beans.critic2Agent(model, streaming, memory)).isNotNull();
  }
}
