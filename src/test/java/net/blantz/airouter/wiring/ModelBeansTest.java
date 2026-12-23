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

import static net.blantz.airouter.wiring.OllamaModelFactoryTest.ollama;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.model.ollama.OllamaStreamingChatModel;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import net.blantz.airouter.gate.NodeGates;
import net.blantz.airouter.gate.Priority;
import net.blantz.airouter.registry.BackendConfig;
import net.blantz.airouter.registry.BackendRegistry;
import net.blantz.airouter.registry.FailoverChatModel;
import net.blantz.airouter.registry.FailoverStreamingChatModel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

@ExtendWith(MockitoExtension.class)
@DisplayName("ModelBeans")
class ModelBeansTest {

  @Mock private BackendConfig backendConfig;
  @Mock private BackendRegistry backendRegistry;

  private ModelBeans models;

  @BeforeEach
  void setUp() {
    models = new ModelBeans(backendConfig, backendRegistry, null);
  }

  private static BackendConfig.Entry backend(String url, String model, String timeout) {
    BackendConfig.Entry b = new BackendConfig.Entry();
    b.setUrl(url);
    b.setDefaultModel(model);
    b.setTimeout(timeout);
    return b;
  }

  @Test
  @DisplayName("plannerModel builds an OllamaChatModel from the plan backend")
  void plannerModelHappy() {
    when(backendConfig.findByRole("plan"))
        .thenReturn(Optional.of(backend("http://plan:11434", "llama3.2", "60s")));
    assertNotNull(models.plannerModel());
  }

  @Test
  @DisplayName("numCtx returns the backend's num_ctx when set, else null (Ollama default)")
  void numCtxHelper() {
    BackendConfig.Entry unset = backend("http://plan:11434", "llama3.2", "60s");
    BackendConfig.Entry set = backend("http://plan:11434", "llama3.2", "60s");
    set.setNumCtx(16384);
    assertAll(
        () -> assertNull(OllamaModelFactory.numCtx(unset)),
        () -> assertEquals(16384, OllamaModelFactory.numCtx(set)));
  }

  @Test
  @DisplayName("plannerModel sends the plan backend's num_ctx")
  void plannerModelUsesNumCtx() {
    BackendConfig.Entry b = backend("http://plan:11434", "llama3.2", "60s");
    b.setNumCtx(8192);
    when(backendConfig.findByRole("plan")).thenReturn(Optional.of(b));
    dev.langchain4j.model.ollama.OllamaChatModel model =
        (dev.langchain4j.model.ollama.OllamaChatModel) models.plannerModel();
    assertEquals(8192, model.defaultRequestParameters().numCtx());
  }

  @Test
  @DisplayName("the jobs' models use the brainiac and fast roles' first backends (cluster-build#9)")
  void jobModels() {
    BackendConfig.Entry strong = backend("http://s:11434", "gpt-oss", "60s");
    strong.setRole("brainiac");
    BackendConfig.Entry fast = backend("http://f:11434", "qwen", "60s");
    fast.setRole("fast");
    when(backendConfig.findByType("ollama")).thenReturn(List.of(strong, fast));
    assertAll(
        () ->
            assertInstanceOf(
                dev.langchain4j.model.ollama.OllamaChatModel.class, models.jobStrongModel()),
        () ->
            assertInstanceOf(
                dev.langchain4j.model.ollama.OllamaChatModel.class, models.jobFastModel()));
  }

  @Test
  @DisplayName("a role with two Ollama backends gets failover models over both (Ai-router#17)")
  void roleFailoverModels() {
    BackendConfig.Entry a = backend("http://a:11434", "m1", "60s");
    BackendConfig.Entry b = backend("http://b:11434", "m2", "60s");
    a.setId("a");
    b.setId("b");
    a.setRole("plan");
    b.setRole("plan");
    BackendConfig.Entry off = backend("", "m3", "60s");
    off.setRole("plan");
    BackendConfig.Entry other = backend("http://c:11434", "m4", "60s");
    other.setRole("code");
    when(backendConfig.findByType("ollama")).thenReturn(List.of(a, off, other, b));
    assertAll(
        () -> assertInstanceOf(FailoverChatModel.class, models.plannerModel()),
        () -> assertInstanceOf(FailoverStreamingChatModel.class, models.plannerStreamingModel()),
        () ->
            assertInstanceOf(
                dev.langchain4j.model.ollama.OllamaChatModel.class, models.coderModel()));
  }

  private static BackendConfig config(final BackendConfig.Entry... entries) {
    final BackendConfig c = new BackendConfig();
    c.setBackends(List.of(entries));
    return c;
  }

  @Test
  @DisplayName("a role with one backend among others' gets the plain models")
  void aRoleWithOneBackendAmongOthersGetsThePlainModels() {
    models =
        new ModelBeans(
            config(ollama("p", "plan", "m-plan"), ollama("c", "code", "m-code")),
            backendRegistry,
            null);

    final ChatModel planner = models.plannerModel();
    final StreamingChatModel streaming = models.plannerStreamingModel();

    assertAll(
        () -> assertInstanceOf(OllamaChatModel.class, planner),
        () -> assertEquals("m-plan", planner.defaultRequestParameters().modelName()),
        () -> assertInstanceOf(OllamaStreamingChatModel.class, streaming),
        () -> assertEquals("m-plan", streaming.defaultRequestParameters().modelName()));
  }

  @ParameterizedTest(name = "URL [{0}]")
  @NullSource
  @ValueSource(strings = {"", " "})
  @DisplayName("a role's backend without a URL is left out")
  void aBackendWithoutAUrlIsLeftOutOfItsRole(final String noUrl) {
    final BackendConfig.Entry off = ollama("off", "plan", "m-off");
    off.setUrl(noUrl);
    models = new ModelBeans(config(off, ollama("p", "plan", "m-plan")), backendRegistry, null);

    final ChatModel planner = models.plannerModel();

    assertInstanceOf(OllamaChatModel.class, planner);
    assertEquals("m-plan", planner.defaultRequestParameters().modelName());
  }

  @Test
  @DisplayName("the models' calls wait in the node gates when there are some")
  void theModelsCallsWaitInTheNodeGatesWhenThereAreSome() throws Exception {
    final NodeGates gates = OllamaModelFactoryTest.refusingGates();
    final StaticListableBeanFactory beans = new StaticListableBeanFactory();
    beans.addBean("nodeGates", gates);
    models =
        new ModelBeans(
            config(ollama("p", "plan", "m-plan")),
            backendRegistry,
            beans.getBeanProvider(NodeGates.class));

    assertThrows(RuntimeException.class, () -> models.plannerModel().chat("hi"));

    verify(gates, atLeastOnce()).acquire(anyString(), any(), any(Priority.class));
  }

  @Test
  @DisplayName("plannerStreamingModel builds from the plan backend, and throws without one")
  void plannerStreamingModel() {
    when(backendConfig.findByRole("plan"))
        .thenReturn(Optional.of(backend("http://plan:11434", "llama3.2", "60s")))
        .thenReturn(Optional.empty());
    assertAll(
        () -> assertNotNull(models.plannerStreamingModel()),
        () -> assertThrows(IllegalStateException.class, () -> models.plannerStreamingModel()));
  }

  @Test
  @DisplayName("plannerModel throws when no plan backend is configured")
  void plannerModelMissing() {
    when(backendConfig.findByRole("plan")).thenReturn(Optional.empty());
    assertThrows(IllegalStateException.class, () -> models.plannerModel());
  }

  @Test
  @DisplayName("coderModel throws when no code backend is configured")
  void coderModelMissing() {
    when(backendConfig.findByRole("code")).thenReturn(Optional.empty());
    assertThrows(IllegalStateException.class, () -> models.coderModel());
  }

  @Test
  @DisplayName("coderStreamingModel throws when no code backend is configured")
  void coderStreamingModelMissing() {
    when(backendConfig.findByRole("code")).thenReturn(Optional.empty());
    assertThrows(IllegalStateException.class, () -> models.coderStreamingModel());
  }

  @Test
  @DisplayName("critic1Model throws when no review backend is configured")
  void critic1ModelMissing() {
    when(backendConfig.findByType("ollama")).thenReturn(List.of());
    IllegalStateException ex =
        assertThrows(IllegalStateException.class, () -> models.critic1Model());
    assertTrue(ex.getMessage().contains("at least one"), ex.getMessage());
  }

  @Test
  @DisplayName("critic1StreamingModel throws when no review backend is configured")
  void critic1StreamingModelMissing() {
    when(backendConfig.findByType("ollama")).thenReturn(List.of());
    assertThrows(IllegalStateException.class, () -> models.critic1StreamingModel());
  }

  @Test
  @DisplayName("critic2Model throws when fewer than two review backends exist")
  void critic2ModelMissing() {
    when(backendConfig.findByType("ollama")).thenReturn(List.of());
    assertThrows(IllegalStateException.class, () -> models.critic2Model());
  }

  @Test
  @DisplayName("critic2StreamingModel throws when fewer than two review backends exist")
  void critic2StreamingModelMissing() {
    when(backendConfig.findByType("ollama")).thenReturn(List.of());
    assertThrows(IllegalStateException.class, () -> models.critic2StreamingModel());
  }

  @Test
  @DisplayName("critic2Model picks the second review backend when two exist")
  void critic2ModelHappy() {
    BackendConfig.Entry review1 = backend("http://r1:11434", "qwen2.5:7b", "60s");
    review1.setRole("review");
    review1.setType("ollama");
    BackendConfig.Entry review2 = backend("http://r2:11434", "qwen2.5:7b", "60s");
    review2.setRole("review");
    review2.setType("ollama");
    when(backendConfig.findByType("ollama")).thenReturn(List.of(review1, review2));
    assertNotNull(models.critic2Model());
  }

  @Test
  @DisplayName("all four critic beans disable thinking (qwen3.6 otherwise spends numPredict on it)")
  void criticModelsDisableThinking() {
    BackendConfig.Entry review1 = backend("http://r1:11434", "qwen3.6:35b-mlx", "60s");
    review1.setRole("review");
    review1.setType("ollama");
    BackendConfig.Entry review2 = backend("http://r2:11434", "qwen3.6:35b-mlx", "60s");
    review2.setRole("review");
    review2.setType("ollama");
    when(backendConfig.findByType("ollama")).thenReturn(List.of(review1, review2));
    assertAll(
        () -> assertEquals(Boolean.FALSE, think(models.critic1Model().defaultRequestParameters())),
        () ->
            assertEquals(
                Boolean.FALSE, think(models.critic1StreamingModel().defaultRequestParameters())),
        () -> assertEquals(Boolean.FALSE, think(models.critic2Model().defaultRequestParameters())),
        () ->
            assertEquals(
                Boolean.FALSE, think(models.critic2StreamingModel().defaultRequestParameters())));
  }

  @Test
  @DisplayName(
      "every role's chat and streaming beans have identical options and the backend's num_ctx")
  void chatAndStreamingTwinsMatch() {
    BackendConfig.Entry code = backend("http://code:11434", "qwen3.8:27b-mlx", "300s");
    code.setNumCtx(16384);
    BackendConfig.Entry review1 = backend("http://r1:11434", "qwen3.6:35b-mlx", "120s");
    review1.setRole("review");
    review1.setNumCtx(8192);
    BackendConfig.Entry review2 = backend("http://r2:11434", "qwen3.6:35b-mlx", "120s");
    review2.setRole("review");
    review2.setNumCtx(12288);
    BackendConfig.Entry strong = backend("http://strong:11434", "gpt-oss:120b", "300s");
    strong.setNumCtx(32768);
    BackendConfig.Entry fast = backend("http://fast:11434", "qwen3.5:4b", "180s");
    fast.setNumCtx(4096);
    when(backendConfig.findByRole("code")).thenReturn(Optional.of(code));
    when(backendConfig.findByType("ollama")).thenReturn(List.of(review1, review2));
    when(backendConfig.findByRole("brainiac")).thenReturn(Optional.of(strong));
    when(backendConfig.findByRole("fast")).thenReturn(Optional.of(fast));

    record Pair(
        String role,
        BackendConfig.Entry backend,
        dev.langchain4j.model.chat.request.ChatRequestParameters chat,
        dev.langchain4j.model.chat.request.ChatRequestParameters streaming) {}
    List<Pair> pairs =
        List.of(
            new Pair(
                "code",
                code,
                models.coderModel().defaultRequestParameters(),
                models.coderStreamingModel().defaultRequestParameters()),
            new Pair(
                "critic1",
                review1,
                models.critic1Model().defaultRequestParameters(),
                models.critic1StreamingModel().defaultRequestParameters()),
            new Pair(
                "critic2",
                review2,
                models.critic2Model().defaultRequestParameters(),
                models.critic2StreamingModel().defaultRequestParameters()),
            new Pair(
                "strong",
                strong,
                models.strongModel().defaultRequestParameters(),
                models.strongStreamingModel().defaultRequestParameters()),
            new Pair(
                "fast",
                fast,
                models.fastModel().defaultRequestParameters(),
                models.fastStreamingModel().defaultRequestParameters()));
    for (Pair p : pairs) {
      assertEquals(p.chat(), p.streaming(), p.role() + ": chat and streaming options differ");
      assertEquals(
          p.backend().getNumCtx(),
          ((dev.langchain4j.model.ollama.OllamaChatRequestParameters) p.chat()).numCtx(),
          p.role() + ": num_ctx must be the backend's");
      assertEquals(p.backend().getDefaultModel(), p.chat().modelName(), p.role());
    }
  }

  @Test
  @DisplayName(
      "critics come from the Ollama review backends only; a cloud review backend and another"
          + " role's backend are skipped")
  void criticsSkipCloudReviewBackends() {
    BackendConfig real = new BackendConfig();
    BackendConfig.Entry fast = backend("http://f:11434", "m-fast", "60s");
    fast.setRole("fast");
    BackendConfig.Entry cloud = backend("https://api.example.com", "gpt-x", "60s");
    cloud.setRole("review");
    cloud.setType("openai");
    BackendConfig.Entry review1 = backend("http://r1:11434", "qwen3.6:35b-mlx", "60s");
    review1.setRole("review");
    real.setBackends(List.of(fast, cloud, review1));
    models = new ModelBeans(real, backendRegistry, null);

    assertEquals("qwen3.6:35b-mlx", models.critic1Model().defaultRequestParameters().modelName());
    IllegalStateException ex =
        assertThrows(IllegalStateException.class, () -> models.critic2StreamingModel());
    assertTrue(ex.getMessage().contains("at least two"), ex.getMessage());
    assertTrue(ex.getMessage().contains("found 1"), ex.getMessage());
  }

  @Test
  @DisplayName("the role table keeps each role's tuned options")
  void roleOptionsTable() {
    assertAll(
        () ->
            assertEquals(
                new OllamaModelFactory.ModelOptions(0.3, 0.85, null, null, false),
                OllamaModelFactory.Role.PLANNER.options()),
        () ->
            assertEquals(
                new OllamaModelFactory.ModelOptions(0.1, null, 4096, false, true),
                OllamaModelFactory.Role.CODER.options()),
        () ->
            assertEquals(
                new OllamaModelFactory.ModelOptions(0.1, null, 2048, false, true),
                OllamaModelFactory.Role.CRITIC.options()),
        () ->
            assertEquals(
                new OllamaModelFactory.ModelOptions(0.3, 0.85, 4096, null, true),
                OllamaModelFactory.Role.STRONG.options()),
        () ->
            assertEquals(
                new OllamaModelFactory.ModelOptions(0.5, null, 2048, false, true),
                OllamaModelFactory.Role.FAST.options()));
  }

  private static Boolean think(dev.langchain4j.model.chat.request.ChatRequestParameters params) {
    return ((dev.langchain4j.model.ollama.OllamaChatRequestParameters) params).think();
  }

  @Test
  @DisplayName("fastStreamingModel mirrors the fast backend with thinking off")
  void fastStreamingModelBean() {
    when(backendConfig.findByRole("fast"))
        .thenReturn(Optional.of(backend("http://fast:11434", "qwen3.5:4b", "180s")));
    assertEquals(Boolean.FALSE, think(models.fastStreamingModel().defaultRequestParameters()));
  }

  @Test
  @DisplayName("strongStreamingModel is built from the brainiac backend")
  void strongStreamingModelBean() {
    when(backendConfig.findByRole("brainiac"))
        .thenReturn(Optional.of(backend("http://strong:11434", "gpt-oss:120b", "300s")));
    assertNotNull(models.strongStreamingModel());
  }

  @Test
  @DisplayName("strongStreamingModel throws when no brainiac backend is configured")
  void strongStreamingModelMissing() {
    when(backendConfig.findByRole("brainiac")).thenReturn(Optional.empty());
    assertThrows(IllegalStateException.class, () -> models.strongStreamingModel());
  }

  @Test
  @DisplayName("fastModel throws when no fast backend is configured")
  void fastModelMissing() {
    when(backendConfig.findByRole("fast")).thenReturn(Optional.empty());
    assertThrows(IllegalStateException.class, () -> models.fastModel());
  }

  // ── parseDuration ─────────────────────────────────────────────────────────

  @Nested
  @DisplayName("parseDuration")
  class ParseDuration {

    private Duration parse(String value) {
      return OllamaModelFactory.parseDuration(value);
    }

    @Test
    @DisplayName("parses a valid 'Ns' string")
    void valid() throws Exception {
      assertEquals(Duration.ofSeconds(180), parse("180s"));
    }

    @Test
    @DisplayName("falls back to 60s on a non-numeric 'Ns' string (NumberFormatException path)")
    void nonNumeric() throws Exception {
      assertEquals(Duration.ofSeconds(60), parse("abcs"));
    }

    @Test
    @DisplayName("falls back to 60s when the string does not end with 's'")
    void noSuffix() throws Exception {
      assertEquals(Duration.ofSeconds(60), parse("180"));
    }

    @Test
    @DisplayName("falls back to 60s on null")
    void nullValue() throws Exception {
      assertEquals(Duration.ofSeconds(60), parse(null));
    }
  }
}
