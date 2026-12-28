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

import dev.langchain4j.memory.chat.ChatMemoryProvider;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.service.AiServices;
import net.blantz.airouter.agents.CoderAgent;
import net.blantz.airouter.agents.Critic1Agent;
import net.blantz.airouter.agents.Critic2Agent;
import net.blantz.airouter.agents.FastAgent;
import net.blantz.airouter.agents.FusionJudge;
import net.blantz.airouter.agents.PlannerAgent;
import net.blantz.airouter.agents.RagAgent;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The specialist agents, built with {@link AiServices#builder} like {@link
 * ClusterConfig#strongAgent}. They were {@code @AiService} interfaces wired by
 * langchain4j-spring-boot4-starter (EXPLICIT mode, every bean named), the starter's only use here;
 * building them in code dropped that dependency (Ai-router#34). None holds tools: tool use is
 * handled upstream by the router.
 */
@Configuration
public class AgentBeans {

  /**
   * General chat and prompt classification.
   *
   * @param model the fast model
   * @param memory its per-session memory
   * @return the agent
   */
  @Bean
  public FastAgent fastAgent(
      @Qualifier("fastModel") final ChatModel model,
      @Qualifier("fastMemoryProvider") final ChatMemoryProvider memory) {
    return AiServices.builder(FastAgent.class).chatModel(model).chatMemoryProvider(memory).build();
  }

  /**
   * Answers from the document store, on the fast model.
   *
   * @param model the fast model
   * @param streaming its streaming twin
   * @param memory the RAG agent's per-session memory
   * @param retriever the broadest document retriever
   * @return the agent
   */
  @Bean
  public RagAgent ragAgent(
      @Qualifier("fastModel") final ChatModel model,
      @Qualifier("fastStreamingModel") final StreamingChatModel streaming,
      @Qualifier("ragMemoryProvider") final ChatMemoryProvider memory,
      @Qualifier("ragRetriever") final ContentRetriever retriever) {
    return AiServices.builder(RagAgent.class)
        .chatModel(model)
        .streamingChatModel(streaming)
        .chatMemoryProvider(memory)
        .contentRetriever(retriever)
        .build();
  }

  /**
   * Plans, with documents and code context.
   *
   * @param model the plan model
   * @param streaming its streaming twin
   * @param memory its per-session memory
   * @param retriever documents and code context
   * @return the agent
   */
  @Bean
  public PlannerAgent plannerAgent(
      @Qualifier("plannerModel") final ChatModel model,
      @Qualifier("plannerStreamingModel") final StreamingChatModel streaming,
      @Qualifier("plannerMemoryProvider") final ChatMemoryProvider memory,
      @Qualifier("plannerRetriever") final ContentRetriever retriever) {
    return AiServices.builder(PlannerAgent.class)
        .chatModel(model)
        .streamingChatModel(streaming)
        .chatMemoryProvider(memory)
        .contentRetriever(retriever)
        .build();
  }

  /**
   * Writes code, streaming only, with code search context.
   *
   * @param streaming the code model, streaming
   * @param memory its per-session memory
   * @param retriever code search
   * @return the agent
   */
  @Bean
  public CoderAgent coderAgent(
      @Qualifier("coderStreamingModel") final StreamingChatModel streaming,
      @Qualifier("coderMemoryProvider") final ChatMemoryProvider memory,
      @Qualifier("coderRetriever") final ContentRetriever retriever) {
    return AiServices.builder(CoderAgent.class)
        .streamingChatModel(streaming)
        .chatMemoryProvider(memory)
        .contentRetriever(retriever)
        .build();
  }

  /**
   * The first critic.
   *
   * @param model its model
   * @param streaming its streaming twin
   * @param memory its per-session memory
   * @return the agent
   */
  @Bean
  public Critic1Agent critic1Agent(
      @Qualifier("critic1Model") final ChatModel model,
      @Qualifier("critic1StreamingModel") final StreamingChatModel streaming,
      @Qualifier("critic1MemoryProvider") final ChatMemoryProvider memory) {
    return AiServices.builder(Critic1Agent.class)
        .chatModel(model)
        .streamingChatModel(streaming)
        .chatMemoryProvider(memory)
        .build();
  }

  /**
   * The judge of the {@code fusion} alias: the strong model, streamed, with no memory or tools.
   *
   * @param streaming the strong model's streaming bean
   * @return the judge
   */
  @Bean
  public FusionJudge fusionJudge(
      @Qualifier("strongStreamingModel") final StreamingChatModel streaming) {
    return AiServices.builder(FusionJudge.class).streamingChatModel(streaming).build();
  }

  /**
   * The second critic.
   *
   * @param model its model
   * @param streaming its streaming twin
   * @param memory its per-session memory
   * @return the agent
   */
  @Bean
  public Critic2Agent critic2Agent(
      @Qualifier("critic2Model") final ChatModel model,
      @Qualifier("critic2StreamingModel") final StreamingChatModel streaming,
      @Qualifier("critic2MemoryProvider") final ChatMemoryProvider memory) {
    return AiServices.builder(Critic2Agent.class)
        .chatModel(model)
        .streamingChatModel(streaming)
        .chatMemoryProvider(memory)
        .build();
  }
}
