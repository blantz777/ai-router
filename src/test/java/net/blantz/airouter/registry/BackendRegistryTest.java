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
package net.blantz.airouter.registry;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static net.blantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

@DisplayName("BackendRegistry")
class BackendRegistryTest {

  private WireMockServer wireMock;
  private String baseUrl;

  @BeforeEach
  void setUp() {
    wireMock =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    wireMock.start();
    baseUrl = "http://" + LOOPBACK + ":" + wireMock.port();
  }

  @AfterEach
  void tearDown() {
    wireMock.stop();
  }

  private BackendConfig.Entry prop(
      String id, String url, String type, String apiKey, String defaultModel) {
    BackendConfig.Entry p = new BackendConfig.Entry();
    p.setId(id);
    p.setUrl(url);
    p.setType(type);
    p.setApiKey(apiKey);
    p.setLabel(null); // exercise label-falls-back-to-id in allModels()
    p.setDefaultModel(defaultModel);
    return p;
  }

  private BackendRegistry registry(BackendConfig.Entry... props) {
    BackendConfig cfg = new BackendConfig();
    cfg.setBackends(List.of(props));
    return new BackendRegistry(cfg);
  }

  // ── Discovery: Ollama ───────────────────────────────────────────────────

  @Test
  @DisplayName("refresh discovers Ollama models and indexes them; backend stays healthy")
  void ollamaDiscoverySuccess() {
    wireMock.stubFor(
        get(urlEqualTo("/api/tags"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody(
                        "{\"models\":[{\"name\":\"llama3.2\"},{\"name\":\"qwen2.5\"},{\"name\":\"\"}]}")));

    BackendRegistry reg = registry(prop("mini", baseUrl, "ollama", "", "llama3.2"));
    reg.refresh();

    assertTrue(reg.healthSnapshot().get("mini"));
    // blank name is skipped → 2 models
    List<BackendEntry> resolved = reg.resolve("llama3.2");
    assertEquals(1, resolved.size());
    assertEquals("mini", resolved.get(0).id());
    assertTrue(reg.resolve("").isEmpty());
    assertTrue(reg.resolve("qwen2.5").size() == 1);
  }

  @Test
  @DisplayName("each model's family comes from /api/tags, else once from /api/show (Ai-router#25)")
  void ollamaFamilies() {
    wireMock.stubFor(
        get(urlEqualTo("/api/tags"))
            .willReturn(
                okJson(
                    "{\"models\":[{\"name\":\"fam-oss:1b\",\"details\":{\"family\":\"gptoss\"}},"
                        + "{\"name\":\"fam-mlx:1b\",\"details\":{\"family\":\"\"}},"
                        + "{\"name\":\"fam-down:1b\"},{\"name\":\"fam-bad:1b\"}]}")));
    wireMock.stubFor(
        post(urlEqualTo("/api/show"))
            .withRequestBody(containing("fam-mlx"))
            .willReturn(okJson("{\"details\":{\"family\":\"qwen3_5\"}}")));
    wireMock.stubFor(
        post(urlEqualTo("/api/show"))
            .withRequestBody(containing("fam-down"))
            .willReturn(aResponse().withStatus(404)));
    wireMock.stubFor(
        post(urlEqualTo("/api/show"))
            .withRequestBody(containing("fam-bad"))
            .willReturn(
                aResponse()
                    .withFault(
                        com.github.tomakehurst.wiremock.http.Fault.CONNECTION_RESET_BY_PEER)));

    BackendRegistry reg = registry(prop("mini", baseUrl, "ollama", "", "fam-oss:1b"));
    reg.refresh();
    reg.refresh();

    assertEquals(
        java.util.Optional.of("gptoss"), net.blantz.airouter.effort.ModelFamilies.of("fam-oss:1b"));
    assertEquals(
        java.util.Optional.of("qwen3_5"),
        net.blantz.airouter.effort.ModelFamilies.of("fam-mlx:1b"));
    assertTrue(net.blantz.airouter.effort.ModelFamilies.known("fam-down:1b"));
    assertTrue(net.blantz.airouter.effort.ModelFamilies.known("fam-bad:1b"));
    // Asked once each, not again on the second refresh.
    wireMock.verify(3, postRequestedFor(urlEqualTo("/api/show")));
  }

  @Test
  @DisplayName("interrupted while asking /api/show: the model is still indexed, the interrupt kept")
  void interruptedWhileAskingForAFamily() throws Exception {
    wireMock.stubFor(
        get(urlEqualTo("/api/tags"))
            .willReturn(okJson("{\"models\":[{\"name\":\"fam-interrupt:1b\"}]}")));
    // The answer is held back so the refresh is still waiting for it when the interrupt comes.
    wireMock.stubFor(
        post(urlEqualTo("/api/show"))
            .willReturn(okJson("{\"details\":{\"family\":\"x\"}}").withFixedDelay(10_000)));
    BackendRegistry reg = registry(prop("a", baseUrl, "ollama", "", "fam-interrupt:1b"));
    AtomicBoolean interrupted = new AtomicBoolean();
    Thread t =
        new Thread(
            () -> {
              reg.refresh();
              interrupted.set(Thread.currentThread().isInterrupted());
            });
    t.start();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (wireMock.findAll(postRequestedFor(urlEqualTo("/api/show"))).isEmpty()) {
      if (System.nanoTime() > deadline) throw new AssertionError("no /api/show request");
      Thread.sleep(5);
    }
    t.interrupt();
    t.join(5000);
    assertFalse(t.isAlive());
    assertTrue(interrupted.get());
    assertEquals(1, reg.resolve("fam-interrupt:1b").size());
  }

  // ── Discovery: OpenAI / Anthropic ─────────────────────────────────────────

  @Test
  @DisplayName("refresh discovers OpenAI models with Bearer auth header")
  void openAiDiscoverySuccess() {
    wireMock.stubFor(
        get(urlEqualTo("/v1/models"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody("{\"data\":[{\"id\":\"gpt-4\"},{\"id\":\"\"}]}")));

    BackendRegistry reg = registry(prop("groq", baseUrl, "openai", "secret", "gpt-4"));
    reg.refresh();

    assertEquals(1, reg.resolve("gpt-4").size());
    // The blank id is not a model.
    assertTrue(reg.resolve("").isEmpty());
    assertEquals(1, reg.allModels().size());
    wireMock.verify(
        getRequestedFor(urlEqualTo("/v1/models"))
            .withHeader("Authorization", equalTo("Bearer secret")));
  }

  @Test
  @DisplayName("refresh discovers OpenAI models without auth header when apiKey is blank")
  void openAiDiscoveryNoAuth() {
    wireMock.stubFor(
        get(urlEqualTo("/v1/models"))
            .willReturn(
                aResponse().withStatus(200).withBody("{\"data\":[{\"id\":\"local-model\"}]}")));

    BackendRegistry reg = registry(prop("local", baseUrl, "openai", "", "local-model"));
    reg.refresh();

    assertEquals(1, reg.resolve("local-model").size());
    wireMock.verify(getRequestedFor(urlEqualTo("/v1/models")).withoutHeader("Authorization"));
  }

  @Test
  @DisplayName("refresh discovers Anthropic models with x-api-key header")
  void anthropicDiscoverySuccess() {
    wireMock.stubFor(
        get(urlEqualTo("/v1/models"))
            .willReturn(
                aResponse().withStatus(200).withBody("{\"data\":[{\"id\":\"claude-3\"}]}")));

    BackendRegistry reg = registry(prop("anthropic", baseUrl, "anthropic", "ak", "claude-3"));
    reg.refresh();

    assertEquals(1, reg.resolve("claude-3").size());
    wireMock.verify(
        getRequestedFor(urlEqualTo("/v1/models"))
            .withHeader("x-api-key", equalTo("ak"))
            .withHeader("anthropic-version", equalTo("2023-06-01")));
  }

  // ── Discovery: Gemini ───────────────────────────────────────────────────

  @Test
  @DisplayName("refresh discovers Gemini models, strips models/ prefix, appends key query param")
  void geminiDiscoverySuccess() {
    wireMock.stubFor(
        get(urlPathEqualTo("/v1beta/models"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody(
                        "{\"models\":[{\"name\":\"models/gemini-2.0-flash\"},{\"name\":\"bare-name\"},{\"name\":\"\"},{\"name\":\"models/\"}]}")));

    BackendRegistry reg = registry(prop("gem", baseUrl, "gemini", "gkey", "gemini-2.0-flash"));
    reg.refresh();

    assertEquals(1, reg.resolve("gemini-2.0-flash").size());
    assertEquals(1, reg.resolve("bare-name").size());
    // A name that is blank, or blank once its prefix is gone, is not a model.
    assertTrue(reg.resolve("").isEmpty());
    assertEquals(2, reg.allModels().size());
    wireMock.verify(
        getRequestedFor(urlPathEqualTo("/v1beta/models")).withQueryParam("key", equalTo("gkey")));
  }

  @Test
  @DisplayName("Gemini discovery without apiKey omits the key query param")
  void geminiDiscoveryNoKey() {
    wireMock.stubFor(
        get(urlPathEqualTo("/v1beta/models"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody("{\"models\":[{\"name\":\"models/gemini-flash\"}]}")));

    BackendRegistry reg = registry(prop("gem", baseUrl, "gemini", "", "gemini-flash"));
    reg.refresh();

    assertEquals(1, reg.resolve("gemini-flash").size());
    wireMock.verify(
        getRequestedFor(urlPathEqualTo("/v1beta/models")).withQueryParam("key", absent()));
  }

  @Test
  @DisplayName("OpenAI discovery non-200 marks backend unhealthy (HTTP throw path)")
  void openAiDiscoveryNon200() {
    wireMock.stubFor(
        get(urlEqualTo("/v1/models")).willReturn(aResponse().withStatus(401).withBody("nope")));
    BackendRegistry reg = registry(prop("groq", baseUrl, "openai", "k", "m"));
    reg.refresh();
    assertFalse(reg.healthSnapshot().get("groq"));
  }

  @Test
  @DisplayName("Anthropic discovery non-200 marks backend unhealthy (HTTP throw path)")
  void anthropicDiscoveryNon200() {
    wireMock.stubFor(get(urlEqualTo("/v1/models")).willReturn(aResponse().withStatus(403)));
    BackendRegistry reg = registry(prop("ant", baseUrl, "anthropic", "k", "m"));
    reg.refresh();
    assertFalse(reg.healthSnapshot().get("ant"));
  }

  @Test
  @DisplayName("Gemini discovery non-200 marks backend unhealthy (HTTP throw path)")
  void geminiDiscoveryNon200() {
    wireMock.stubFor(get(urlPathEqualTo("/v1beta/models")).willReturn(aResponse().withStatus(500)));
    BackendRegistry reg = registry(prop("gem", baseUrl, "gemini", "k", "m"));
    reg.refresh();
    assertFalse(reg.healthSnapshot().get("gem"));
  }

  // ── Health transitions ────────────────────────────────────────────────────

  @Test
  @DisplayName("non-200 during refresh marks the backend unhealthy and drops its models")
  void refreshNon200MarksUnhealthy() {
    wireMock.stubFor(
        get(urlEqualTo("/api/tags")).willReturn(aResponse().withStatus(503).withBody("down")));

    BackendRegistry reg = registry(prop("mini", baseUrl, "ollama", "", "m"));
    reg.refresh();

    assertFalse(reg.healthSnapshot().get("mini"));
    assertTrue(reg.resolve("m").isEmpty());
  }

  @Test
  @DisplayName("unreachable backend during refresh marks it unhealthy (exception path)")
  void refreshUnreachableMarksUnhealthy() {
    BackendRegistry reg = registry(prop("dead", "http://localhost:1", "ollama", "", "m"));
    reg.refresh();
    assertFalse(reg.healthSnapshot().get("dead"));
  }

  @Test
  @DisplayName("down→up transition: a recovered backend is healthy again after refresh")
  void downThenUpTransition() {
    // First refresh: fail → unhealthy
    wireMock.stubFor(get(urlEqualTo("/api/tags")).willReturn(aResponse().withStatus(500)));
    BackendRegistry reg = registry(prop("mini", baseUrl, "ollama", "", "llama3.2"));
    reg.refresh();
    assertFalse(reg.healthSnapshot().get("mini"));

    // Replace stub: succeed → healthy
    wireMock.resetAll();
    wireMock.stubFor(
        get(urlEqualTo("/api/tags"))
            .willReturn(
                aResponse().withStatus(200).withBody("{\"models\":[{\"name\":\"llama3.2\"}]}")));
    reg.refresh();
    assertTrue(reg.healthSnapshot().get("mini"));
    assertEquals(1, reg.resolve("llama3.2").size());
  }

  @Test
  @DisplayName("up→down transition: a healthy backend goes unhealthy after a failing refresh")
  void upThenDownTransition() {
    wireMock.stubFor(
        get(urlEqualTo("/api/tags"))
            .willReturn(
                aResponse().withStatus(200).withBody("{\"models\":[{\"name\":\"llama3.2\"}]}")));
    BackendRegistry reg = registry(prop("mini", baseUrl, "ollama", "", "llama3.2"));
    reg.refresh();
    assertTrue(reg.healthSnapshot().get("mini"));

    wireMock.resetAll();
    wireMock.stubFor(get(urlEqualTo("/api/tags")).willReturn(aResponse().withStatus(500)));
    reg.refresh();
    assertFalse(reg.healthSnapshot().get("mini"));
  }

  @Test
  @DisplayName("sentInitialUpdate flag: first all-healthy refresh logs initial update")
  void sentInitialUpdateFirstHealthy() {
    wireMock.stubFor(
        get(urlEqualTo("/api/tags"))
            .willReturn(
                aResponse().withStatus(200).withBody("{\"models\":[{\"name\":\"llama3.2\"}]}")));
    BackendRegistry reg = registry(prop("mini", baseUrl, "ollama", "", "llama3.2"));

    // Field starts false
    assertFalse((boolean) ReflectionTestUtils.getField(reg, "sentInitialUpdate"));
    reg.refresh();
    // After first refresh it flips true (the !sentInitialUpdate branch)
    assertTrue((boolean) ReflectionTestUtils.getField(reg, "sentInitialUpdate"));

    // A second all-healthy refresh: !sentInitialUpdate is false AND unhealthy==0 → no re-log,
    // flag stays true.
    reg.refresh();
    assertTrue((boolean) ReflectionTestUtils.getField(reg, "sentInitialUpdate"));
  }

  @Test
  @DisplayName("initialize() runs the startup refresh")
  void initializeRunsRefresh() {
    wireMock.stubFor(
        get(urlEqualTo("/api/tags"))
            .willReturn(
                aResponse().withStatus(200).withBody("{\"models\":[{\"name\":\"llama3.2\"}]}")));
    BackendRegistry reg = registry(prop("mini", baseUrl, "ollama", "", "llama3.2"));
    reg.initialize();
    assertEquals(1, reg.resolve("llama3.2").size());
  }

  // ── markUnhealthy ───────────────────────────────────────────────────────

  @Test
  @DisplayName("markUnhealthy flips a known backend's health flag")
  void markUnhealthyKnown() {
    wireMock.stubFor(
        get(urlEqualTo("/api/tags"))
            .willReturn(aResponse().withStatus(200).withBody("{\"models\":[{\"name\":\"m\"}]}")));
    BackendRegistry reg = registry(prop("mini", baseUrl, "ollama", "", "m"));
    reg.refresh();
    assertTrue(reg.healthSnapshot().get("mini"));

    reg.markUnhealthy("mini");
    assertFalse(reg.healthSnapshot().get("mini"));
    // resolve now filters it out
    assertTrue(reg.resolve("m").isEmpty());
  }

  @Test
  @DisplayName("a backend going down is logged once, however often it is marked")
  void goingDownIsLoggedOnce() {
    Logger logger = (Logger) LoggerFactory.getLogger(BackendRegistry.class);
    ListAppender<ILoggingEvent> logs = new ListAppender<>();
    Level level = logger.getLevel();
    logger.setLevel(Level.INFO);
    logs.start();
    logger.addAppender(logs);
    try {
      BackendRegistry reg = registry(prop("a", baseUrl, "ollama", "", "m"));
      reg.markUnhealthy("a");
      reg.markUnhealthy("a");
    } finally {
      logger.detachAppender(logs);
      logger.setLevel(level);
    }
    assertEquals(
        1,
        logs.list.stream()
            .filter(e -> e.getLevel() == Level.WARN)
            .filter(e -> e.getFormattedMessage().contains("marked 'a' unhealthy"))
            .count());
  }

  @Test
  @DisplayName("markHealthy brings a backend back and says whether it was down; unknown ids aren't")
  void markHealthySaysWhetherItWasDown() {
    BackendRegistry reg = registry(prop("a", baseUrl, "ollama", "", "m"));
    assertFalse(reg.isHealthy("ghost"));
    assertFalse(reg.markHealthy("ghost"));
    assertTrue(reg.isHealthy("a"));
    assertFalse(reg.markHealthy("a"), "it was healthy already");
    reg.markUnhealthy("a");
    assertFalse(reg.isHealthy("a"));
    assertTrue(reg.markHealthy("a"));
    assertTrue(reg.isHealthy("a"));
  }

  @Test
  @DisplayName("markUnhealthy is a no-op for an unknown backend id")
  void markUnhealthyUnknown() {
    BackendRegistry reg = registry(prop("mini", baseUrl, "ollama", "", "m"));
    reg.markUnhealthy("does-not-exist"); // null flag branch, no exception
    assertEquals(1, reg.healthSnapshot().size());
  }

  // ── resolve: ordering / primary ─────────────────────────────────────────

  @Test
  @DisplayName("resolve puts the default-model backend (primary) first, keeps others' order")
  void resolvePrimaryFirst() {
    // Two backends both serve "shared-model"; only b2 has it as default-model.
    wireMock.stubFor(
        get(urlEqualTo("/api/tags"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody("{\"models\":[{\"name\":\"shared-model\"}]}")));

    BackendRegistry reg =
        registry(
            prop("b1", baseUrl, "ollama", "", "other-default"),
            prop("b2", baseUrl, "ollama", "", "shared-model"));
    reg.refresh();

    List<BackendEntry> resolved = reg.resolve("shared-model");
    assertEquals(2, resolved.size());
    assertEquals("b2", resolved.get(0).id()); // primary first
    assertEquals("b1", resolved.get(1).id());
  }

  @Test
  @DisplayName("two primaries keep their order, and a primary listed first stays first")
  void resolveKeepsOrderAmongPrimaries() {
    wireMock.stubFor(
        get(urlEqualTo("/api/tags")).willReturn(okJson("{\"models\":[{\"name\":\"m\"}]}")));
    BackendRegistry both =
        registry(prop("p1", baseUrl, "ollama", "", "m"), prop("p2", baseUrl, "ollama", "", "m"));
    both.refresh();
    assertEquals(List.of("p1", "p2"), both.resolve("m").stream().map(BackendEntry::id).toList());

    BackendRegistry first =
        registry(prop("p", baseUrl, "ollama", "", "m"), prop("o", baseUrl, "ollama", "", "x"));
    first.refresh();
    assertEquals(List.of("p", "o"), first.resolve("m").stream().map(BackendEntry::id).toList());
  }

  @Test
  @DisplayName("resolve keeps original order when no backend is the primary for the model")
  void resolveNoPrimaryKeepsOrder() {
    // Both serve "shared" but neither has it as default-model → comparator returns 0.
    wireMock.stubFor(
        get(urlEqualTo("/api/tags"))
            .willReturn(
                aResponse().withStatus(200).withBody("{\"models\":[{\"name\":\"shared\"}]}")));

    BackendRegistry reg =
        registry(
            prop("b1", baseUrl, "ollama", "", "def1"), prop("b2", baseUrl, "ollama", "", "def2"));
    reg.refresh();

    List<BackendEntry> resolved = reg.resolve("shared");
    assertEquals(2, resolved.size());
    assertEquals("b1", resolved.get(0).id());
    assertEquals("b2", resolved.get(1).id());
  }

  @Test
  @DisplayName("allModels uses the first listed backend when none designates the model as default")
  void allModelsNoPrimaryFallsBackToFirst() {
    wireMock.stubFor(
        get(urlEqualTo("/api/tags"))
            .willReturn(
                aResponse().withStatus(200).withBody("{\"models\":[{\"name\":\"shared\"}]}")));

    BackendConfig.Entry b1 = prop("b1", baseUrl, "ollama", "", "def1");
    b1.setLabel("First Label");
    BackendConfig.Entry b2 = prop("b2", baseUrl, "ollama", "", "def2");
    b2.setLabel("Second Label");
    BackendRegistry reg = registry(b1, b2);
    reg.refresh();

    List<String[]> models = reg.allModels();
    assertEquals(1, models.size());
    assertEquals("First Label", models.get(0)[1]); // orElse(first listed)
  }

  @Test
  @DisplayName("resolve returns empty list for an unknown model")
  void resolveUnknownModel() {
    BackendRegistry reg = registry(prop("mini", baseUrl, "ollama", "", "m"));
    assertTrue(reg.resolve("nonexistent").isEmpty());
  }

  // ── Informational getters ─────────────────────────────────────────────────

  @Test
  @DisplayName("allModels returns [id,label]; label falls back to id when unset")
  void allModelsLabelFallback() {
    wireMock.stubFor(
        get(urlEqualTo("/api/tags"))
            .willReturn(
                aResponse().withStatus(200).withBody("{\"models\":[{\"name\":\"llama3.2\"}]}")));
    BackendRegistry reg = registry(prop("mini", baseUrl, "ollama", "", "llama3.2"));
    reg.refresh();

    List<String[]> models = reg.allModels();
    assertEquals(1, models.size());
    assertEquals("llama3.2", models.get(0)[0]);
    assertEquals("mini", models.get(0)[1]); // label==id because label unset
  }

  @Test
  @DisplayName("allModels prefers the default-model backend's label as primary")
  void allModelsPrimaryLabel() {
    wireMock.stubFor(
        get(urlEqualTo("/api/tags"))
            .willReturn(
                aResponse().withStatus(200).withBody("{\"models\":[{\"name\":\"shared\"}]}")));

    BackendConfig.Entry b1 = prop("b1", baseUrl, "ollama", "", "other");
    BackendConfig.Entry b2 = prop("b2", baseUrl, "ollama", "", "shared");
    b2.setLabel("Primary B2");
    BackendRegistry reg = registry(b1, b2);
    reg.refresh();

    List<String[]> models = reg.allModels();
    assertEquals(1, models.size());
    assertEquals("Primary B2", models.get(0)[1]);
  }

  @Test
  @DisplayName("ollamaBackends returns only OLLAMA-type backends in order")
  void ollamaBackendsFilter() {
    BackendRegistry reg =
        registry(
            prop("o1", baseUrl, "ollama", "", "m1"),
            prop("g", baseUrl, "openai", "k", "m2"),
            prop("o2", baseUrl, "ollama", "", "m3"));
    List<BackendEntry> ollama = reg.ollamaBackends();
    assertEquals(2, ollama.size());
    assertEquals("o1", ollama.get(0).id());
    assertEquals("o2", ollama.get(1).id());
  }

  @Test
  @DisplayName("allBackends returns every configured backend in declaration order")
  void allBackendsOrder() {
    BackendRegistry reg =
        registry(prop("a", baseUrl, "ollama", "", "m"), prop("b", baseUrl, "openai", "k", "m2"));
    List<BackendEntry> all = reg.allBackends();
    assertEquals(2, all.size());
    assertEquals("a", all.get(0).id());
    assertEquals("b", all.get(1).id());
  }

  @Test
  @DisplayName("healthSnapshot reflects all backends, all healthy at construction")
  void healthSnapshotInitial() {
    BackendRegistry reg =
        registry(prop("a", baseUrl, "ollama", "", "m"), prop("b", baseUrl, "ollama", "", "m2"));
    Map<String, Boolean> snap = reg.healthSnapshot();
    assertEquals(2, snap.size());
    assertTrue(snap.get("a"));
    assertTrue(snap.get("b"));
  }

  @Test
  @DisplayName("mixed cluster: one healthy + one unreachable → partial index, partial health")
  void mixedHealthRefresh() {
    wireMock.stubFor(
        get(urlEqualTo("/api/tags"))
            .willReturn(
                aResponse().withStatus(200).withBody("{\"models\":[{\"name\":\"good\"}]}")));

    BackendRegistry reg =
        registry(
            prop("good", baseUrl, "ollama", "", "good"),
            prop("bad", "http://localhost:1", "ollama", "", "bad"));
    reg.refresh();

    assertTrue(reg.healthSnapshot().get("good"));
    assertFalse(reg.healthSnapshot().get("bad"));
    assertEquals(1, reg.resolve("good").size());
    assertTrue(reg.resolve("bad").isEmpty());
  }

  @Test
  @DisplayName("resolve skips backends whose healthMap entry is null (stale model index)")
  void resolveSkipsNullHealthEntry() {
    wireMock.stubFor(
        get(urlEqualTo("/api/tags"))
            .willReturn(aResponse().withStatus(200).withBody("{\"models\":[{\"name\":\"m\"}]}")));

    BackendRegistry reg = registry(prop("n1", baseUrl, "ollama", "", "m"));
    reg.refresh();

    // Inject a stale id into the model index that has no corresponding healthMap entry.
    @SuppressWarnings("unchecked")
    java.util.Map<String, java.util.List<String>> idx =
        (java.util.Map<String, java.util.List<String>>)
            ReflectionTestUtils.getField(reg, "modelIndex");
    java.util.Map<String, java.util.List<String>> patched = new java.util.HashMap<>(idx);
    java.util.List<String> ids = new java.util.ArrayList<>(patched.get("m"));
    ids.add("ghost-id"); // ghost-id has no entry in healthMap
    patched.put("m", java.util.Collections.unmodifiableList(ids));
    ReflectionTestUtils.setField(reg, "modelIndex", java.util.Collections.unmodifiableMap(patched));

    // resolve must skip ghost-id without throwing
    java.util.List<BackendEntry> result = reg.resolve("m");
    assertEquals(1, result.size());
    assertEquals("n1", result.get(0).id());
  }

  @Test
  @DisplayName("allModels uses id as label when backendById has no entry for the primary id")
  void allModelsNullBackendFallsBackToId() {
    wireMock.stubFor(
        get(urlEqualTo("/api/tags"))
            .willReturn(aResponse().withStatus(200).withBody("{\"models\":[{\"name\":\"m\"}]}")));

    BackendRegistry reg = registry(prop("b1", baseUrl, "ollama", "", "m"));
    reg.refresh();

    // Remove b1 from backendById so the b == null branch (label fallback) is exercised.
    @SuppressWarnings("unchecked")
    java.util.Map<String, BackendEntry> byId =
        (java.util.Map<String, BackendEntry>) ReflectionTestUtils.getField(reg, "backendById");
    java.util.Map<String, BackendEntry> patched = new java.util.HashMap<>(byId);
    patched.remove("b1");
    ReflectionTestUtils.setField(reg, "backendById", patched);

    java.util.List<String[]> models = reg.allModels();
    assertEquals(1, models.size());
    assertEquals("m", models.get(0)[0]);
    assertEquals("b1", models.get(0)[1]); // label falls back to id
  }

  // ── findByRole ────────────────────────────────────────────────────────────

  @Test
  @DisplayName("findByRole returns the healthy backend with the matching role")
  void findByRoleReturnsMatch() {
    wireMock.stubFor(
        get(urlEqualTo("/api/tags"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody("{\"models\":[{\"name\":\"qwen2.5vl:7b\"}]}")));

    BackendConfig.Entry visionEntry = prop("vision1", baseUrl, "ollama", "", "qwen2.5vl:7b");
    visionEntry.setRole("vision");
    BackendRegistry reg = registry(visionEntry);
    reg.refresh();

    java.util.Optional<BackendEntry> found = reg.findByRole("vision");
    assertTrue(found.isPresent());
    assertEquals("vision1", found.get().id());
  }

  @Test
  @DisplayName("findByRole returns empty when no backend has the role")
  void findByRoleNoMatch() {
    BackendRegistry reg = registry(prop("b1", baseUrl, "ollama", "", "m"));

    assertFalse(reg.findByRole("vision").isPresent());
  }

  @Test
  @DisplayName("findByRole skips an unhealthy backend with the matching role")
  void findByRoleSkipsUnhealthy() {
    wireMock.stubFor(get(urlEqualTo("/api/tags")).willReturn(aResponse().withStatus(500)));

    BackendConfig.Entry visionEntry = prop("vision1", baseUrl, "ollama", "", "qwen2.5vl:7b");
    visionEntry.setRole("vision");
    BackendRegistry reg = registry(visionEntry);
    reg.refresh(); // discovery fails -> marked unhealthy

    assertFalse(reg.findByRole("vision").isPresent());
  }

  @Test
  @DisplayName("role lookups skip a backend that has no health entry")
  void roleLookupsSkipABackendWithoutHealth() {
    BackendConfig.Entry v = prop("v", baseUrl, "ollama", "", "m");
    v.setRole("vision");
    BackendRegistry reg = registry(v);
    // Every configured backend has an entry, so one can only go missing by hand.
    @SuppressWarnings("unchecked")
    Map<String, AtomicBoolean> health =
        (Map<String, AtomicBoolean>) ReflectionTestUtils.getField(reg, "healthMap");
    health.remove("v");
    assertTrue(reg.findByRole("vision").isEmpty());
    assertTrue(reg.findAllByRole("vision").isEmpty());
  }

  // ── Apple (fm serve) backends: model allowlist, blank URL, role lookups ──

  @Test
  @DisplayName("a models allowlist keeps other discovered models (pcc) out of the index")
  void modelsAllowlist() {
    wireMock.stubFor(
        get(urlEqualTo("/v1/models"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody("{\"data\":[{\"id\":\"system\"},{\"id\":\"pcc\"}]}")));
    BackendConfig.Entry apple = prop("apple-defiant", baseUrl, "openai", "", "system");
    apple.setRole("apple");
    apple.setModels(List.of("system"));
    apple.setContextTokens(4096);
    BackendRegistry reg = registry(apple);
    reg.refresh();

    assertEquals(1, reg.resolve("system").size());
    assertTrue(reg.resolve("pcc").isEmpty());
    BackendEntry entry = reg.allBackends().get(0);
    assertEquals(4096, entry.contextTokens());
    assertEquals(List.of("system"), entry.models());
  }

  @Test
  @DisplayName("a backend with a blank URL is left out (turned off in cluster.properties)")
  void blankUrlSkipped() {
    BackendConfig.Entry off = prop("apple-shuttle", "", "openai", "", "system");
    BackendConfig.Entry unset = prop("apple-other", null, "openai", "", "system");
    BackendConfig.Entry on = prop("apple-defiant", baseUrl, "openai", "", "system");
    BackendRegistry reg = registry(off, unset, on);
    assertEquals(
        List.of("apple-defiant"), reg.allBackends().stream().map(BackendEntry::id).toList());
    assertEquals(Map.of("apple-defiant", true), reg.healthSnapshot());
  }

  @Test
  @DisplayName("findAllByRole lists the healthy backends of a role in priority order")
  void findAllByRole() {
    BackendConfig.Entry a = prop("apple-defiant", baseUrl, "openai", "", "system");
    a.setRole("apple");
    BackendConfig.Entry b = prop("apple-shuttle", baseUrl, "openai", "", "system");
    b.setRole("apple");
    BackendConfig.Entry other = prop("fast", baseUrl, "ollama", "", "m");
    BackendRegistry reg = registry(a, other, b);
    assertEquals(
        List.of("apple-defiant", "apple-shuttle"),
        reg.findAllByRole("apple").stream().map(BackendEntry::id).toList());
    reg.markUnhealthy("apple-defiant");
    assertEquals(
        List.of("apple-shuttle"),
        reg.findAllByRole("apple").stream().map(BackendEntry::id).toList());
  }
}
