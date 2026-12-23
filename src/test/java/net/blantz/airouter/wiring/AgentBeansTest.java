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
package net.blantz.airouter.wiring;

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
