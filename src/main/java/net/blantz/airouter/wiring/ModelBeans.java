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

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.model.ollama.OllamaStreamingChatModel;
import java.util.List;
import net.blantz.airouter.registry.BackendConfig;
import net.blantz.airouter.registry.BackendRegistry;
import net.blantz.airouter.registry.FailoverChatModel;
import net.blantz.airouter.registry.FailoverStreamingChatModel;
import net.blantz.airouter.wiring.OllamaModelFactory.Role;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The agents' chat models (Ai-router#25, out of {@link ClusterConfig}): one chat bean and its
 * streaming twin per role, built by {@link OllamaModelFactory} from the role's backends in {@code
 * backends[*]}, through {@link FailoverChatModel} when a role has more than one (Ai-router#17).
 * Bean names are what the agents wire by.
 */
@Configuration
public class ModelBeans {

  private static final String REVIEW = "review";
  private static final String BRAINIAC = "brainiac";

  private final BackendConfig backendConfig;
  private final BackendRegistry backendRegistry;
  private final net.blantz.airouter.gate.@Nullable NodeGates nodeGates;

  /**
   * Creates the model beans' configuration.
   *
   * @param backendConfig the {@code backends[*]} entries
   * @param backendRegistry backend health, for the failover models
   * @param nodeGates the gates every Ollama call waits in (absent in some tests)
   */
  public ModelBeans(
      final BackendConfig backendConfig,
      final BackendRegistry backendRegistry,
      final ObjectProvider<net.blantz.airouter.gate.NodeGates> nodeGates) {
    this.backendConfig = backendConfig;
    this.backendRegistry = backendRegistry;
    this.nodeGates = nodeGates == null ? null : nodeGates.getIfAvailable();
  }

  /**
   * Planner: the backend with {@code role=plan}.
   *
   * @return the planner {@link OllamaChatModel} bean
   */
  @Bean
  public ChatModel plannerModel() {
    return roleChat("plannerModel", "plan", Role.PLANNER);
  }

  /**
   * Streaming twin of {@link #plannerModel()}, used by {@code PlannerAgent.planStream} so a plan
   * streams as it is written.
   *
   * @return the planner {@link OllamaStreamingChatModel} bean
   */
  @Bean
  public StreamingChatModel plannerStreamingModel() {
    return roleStreaming("plannerStreamingModel", "plan", Role.PLANNER);
  }

  /**
   * Coder: the backend with {@code role=code} (thinking off, numPredict=4096).
   *
   * @return the coder {@link OllamaChatModel} bean
   */
  @Bean
  public ChatModel coderModel() {
    return roleChat("coderModel", "code", Role.CODER);
  }

  /**
   * Streaming twin of {@link #coderModel()}, used by {@link net.blantz.airouter.agents.CoderAgent}
   * so tokens flow back as they are generated (no read timeouts on long generations, and Ollama
   * notices a dropped connection promptly).
   *
   * @return the coder {@link OllamaStreamingChatModel} bean
   */
  @Bean
  public StreamingChatModel coderStreamingModel() {
    return roleStreaming("coderStreamingModel", "code", Role.CODER);
  }

  /**
   * Critic 1: the first Ollama backend with {@code role=review} (thinking off, numPredict=2048).
   *
   * @return the critic-1 {@link OllamaChatModel} bean
   */
  @Bean
  public OllamaChatModel critic1Model() {
    return OllamaModelFactory.chat(
        "critic1Model", reviewBackend(0, "critic1Model"), Role.CRITIC, nodeGates);
  }

  /**
   * Streaming twin of {@link #critic1Model()}, used by {@link
   * net.blantz.airouter.agents.Critic1Agent}.
   *
   * @return the critic-1 {@link OllamaStreamingChatModel} bean
   */
  @Bean
  public OllamaStreamingChatModel critic1StreamingModel() {
    return OllamaModelFactory.streaming(
        "critic1StreamingModel", reviewBackend(0, "critic1StreamingModel"), Role.CRITIC, nodeGates);
  }

  /**
   * Critic 2: the second Ollama backend with {@code role=review}.
   *
   * @return the critic-2 {@link OllamaChatModel} bean
   */
  @Bean
  public OllamaChatModel critic2Model() {
    return OllamaModelFactory.chat(
        "critic2Model", reviewBackend(1, "critic2Model"), Role.CRITIC, nodeGates);
  }

  /**
   * Streaming twin of {@link #critic2Model()}, used by {@link
   * net.blantz.airouter.agents.Critic2Agent}.
   *
   * @return the critic-2 {@link OllamaStreamingChatModel} bean
   */
  @Bean
  public OllamaStreamingChatModel critic2StreamingModel() {
    return OllamaModelFactory.streaming(
        "critic2StreamingModel", reviewBackend(1, "critic2StreamingModel"), Role.CRITIC, nodeGates);
  }

  /**
   * Strong: the backend with {@code role=brainiac}, used by StrongAgent.
   *
   * @return the strong {@link OllamaChatModel} bean
   */
  @Bean
  public ChatModel strongModel() {
    return roleChat("strongModel", BRAINIAC, Role.STRONG);
  }

  /**
   * Streaming twin of {@link #strongModel()}, so brainiac answers can stream instead of arriving
   * whole after up to a minute.
   *
   * @return the strong {@link OllamaStreamingChatModel} bean used by {@code StrongAgent.chatStream}
   */
  @Bean
  public StreamingChatModel strongStreamingModel() {
    return roleStreaming("strongStreamingModel", BRAINIAC, Role.STRONG);
  }

  /**
   * Fast / RAG: the backend with {@code role=fast} (thinking off: the latency-sensitive path).
   *
   * @return the fast {@link OllamaChatModel} bean (shared by FastAgent and RagAgent)
   */
  @Bean
  public ChatModel fastModel() {
    return roleChat("fastModel", "fast", Role.FAST);
  }

  /**
   * Streaming twin of {@link #fastModel()} for {@link
   * net.blantz.airouter.agents.RagAgent#answerStream}, so a RAG answer reaches streaming clients as
   * it is written instead of all at once.
   *
   * @return the fast {@link OllamaStreamingChatModel} bean
   */
  @Bean
  public StreamingChatModel fastStreamingModel() {
    return roleStreaming("fastStreamingModel", "fast", Role.FAST);
  }

  /**
   * Scheduled jobs' brainiac model (cluster-build#9): the strong role's first backend, its calls
   * waiting in the gate at {@code background} priority so a job never holds up a chat.
   *
   * @return the model
   */
  @Bean
  public ChatModel jobStrongModel() {
    return OllamaModelFactory.chat(
        "jobStrongModel",
        ollamaBackendsForRole(BRAINIAC).get(0),
        Role.STRONG,
        nodeGates,
        net.blantz.airouter.gate.Priority.BACKGROUND);
  }

  /**
   * Scheduled jobs' fast model, at {@code background} priority.
   *
   * @return the model
   */
  @Bean
  public ChatModel jobFastModel() {
    return OllamaModelFactory.chat(
        "jobFastModel",
        ollamaBackendsForRole("fast").get(0),
        Role.FAST,
        nodeGates,
        net.blantz.airouter.gate.Priority.BACKGROUND);
  }

  /** The Ollama backends configured with a role, in failover order; fails startup when none is. */
  private List<BackendConfig.Entry> ollamaBackendsForRole(final String role) {
    final List<BackendConfig.Entry> found =
        backendConfig.findByType("ollama").stream()
            .filter(b -> role.equals(b.getRole()))
            .filter(b -> b.getUrl() != null && !b.getUrl().isBlank())
            .toList();
    return found.isEmpty() ? List.of(backendForRole(role)) : found;
  }

  /**
   * A role's chat model: the plain model for its one backend, or a {@link FailoverChatModel} over
   * all of them (Ai-router#17).
   */
  private ChatModel roleChat(final String beanName, final String role, final Role options) {
    final List<BackendConfig.Entry> all = ollamaBackendsForRole(role);
    if (all.size() == 1) return OllamaModelFactory.chat(beanName, all.get(0), options, nodeGates);
    return new FailoverChatModel(
        role,
        all.stream()
            .map(
                b ->
                    new FailoverChatModel.Member<ChatModel>(
                        b.getId(), OllamaModelFactory.chat(beanName, b, options, nodeGates)))
            .toList(),
        backendRegistry);
  }

  /** The streaming twin of {@link #roleChat}. */
  private StreamingChatModel roleStreaming(
      final String beanName, final String role, final Role options) {
    final List<BackendConfig.Entry> all = ollamaBackendsForRole(role);
    if (all.size() == 1) {
      return OllamaModelFactory.streaming(beanName, all.get(0), options, nodeGates);
    }
    return new FailoverStreamingChatModel(
        role,
        all.stream()
            .map(
                b ->
                    new FailoverChatModel.Member<StreamingChatModel>(
                        b.getId(), OllamaModelFactory.streaming(beanName, b, options, nodeGates)))
            .toList(),
        backendRegistry);
  }

  /**
   * Returns the Ollama backend with {@code role=review} at {@code index} (0 = critic 1, 1 = critic
   * 2), in declaration order, or fails startup. Cloud backends are never critics.
   */
  private BackendConfig.Entry reviewBackend(final int index, final String beanName) {
    final List<BackendConfig.Entry> reviewBackends =
        backendConfig.findByType("ollama").stream()
            .filter(backend -> REVIEW.equals(backend.getRole()))
            .toList();
    if (reviewBackends.size() <= index) {
      throw new IllegalStateException(
          beanName
              + " requires at least "
              + (index == 0 ? "one" : "two")
              + " backend(s) with type=ollama and role='review' in backends[*].*, found "
              + reviewBackends.size());
    }
    return reviewBackends.get(index);
  }

  /**
   * The first backend (of any type) with the given role, or fails startup.
   *
   * @param backendConfig the {@code backends[*]} entries
   * @param role the role
   * @return the backend
   */
  static BackendConfig.Entry backendForRole(final BackendConfig backendConfig, final String role) {
    return backendConfig
        .findByRole(role)
        .orElseThrow(
            () ->
                new IllegalStateException(
                    "No backend with role='" + role + "' configured in backends[*].*"));
  }

  private BackendConfig.Entry backendForRole(final String role) {
    return backendForRole(backendConfig, role);
  }
}
