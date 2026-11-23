package com.lantz.airouter.warmup;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.lantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.when;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.lantz.airouter.registry.BackendEntry;
import com.lantz.airouter.registry.BackendRegistry;
import com.lantz.airouter.registry.BackendType;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
@DisplayName("ModelWarmupService")
class ModelWarmupServiceTest {

  @Mock private BackendRegistry backendRegistry;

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

  private ModelWarmupService buildService(boolean chatOk, boolean generateOk) {
    List<BackendEntry> backends =
        List.of(
            new BackendEntry(
                "fast", baseUrl, BackendType.OLLAMA, "fast", "", "Fast", "fast-model", "60s"),
            new BackendEntry(
                "macpro",
                baseUrl,
                BackendType.OLLAMA,
                "plan",
                "",
                "Mac Pro",
                "macpro-model",
                "180s"),
            new BackendEntry(
                "mini1", baseUrl, BackendType.OLLAMA, "code", "", "Mini 1", "mini1-model", "180s"),
            new BackendEntry(
                "mini2", baseUrl, BackendType.OLLAMA, "review", "", "Mini 2", "mini2-model", "60s"),
            new BackendEntry(
                "mini3",
                baseUrl,
                BackendType.OLLAMA,
                "review",
                "",
                "Mini 3",
                "mini3-model",
                "60s"));
    when(backendRegistry.ollamaBackends()).thenReturn(backends);

    ModelWarmupService svc = new ModelWarmupService(backendRegistry);
    ReflectionTestUtils.setField(svc, "imageUrl", baseUrl);
    ReflectionTestUtils.setField(svc, "imageModel", "image-model");
    // Keep retries fast in tests; production default is 3s (see application.properties).
    ReflectionTestUtils.setField(svc, "retryDelayMs", 10L);

    if (chatOk) {
      wireMock.stubFor(
          post(urlEqualTo("/api/chat"))
              .willReturn(
                  aResponse().withStatus(200).withBody("{\"message\":{\"content\":\"hi\"}}")));
    } else {
      wireMock.stubFor(
          post(urlEqualTo("/api/chat"))
              .willReturn(aResponse().withStatus(500).withBody("internal error")));
    }

    if (generateOk) {
      wireMock.stubFor(
          post(urlEqualTo("/api/generate"))
              .willReturn(aResponse().withStatus(200).withBody("{\"response\":\"ok\"}")));
    } else {
      wireMock.stubFor(
          post(urlEqualTo("/api/generate"))
              .willReturn(aResponse().withStatus(503).withBody("service unavailable")));
    }

    return svc;
  }

  @Test
  @DisplayName("warmUp completes with 200 OK from all nodes")
  void warmUpSuccess() {
    ModelWarmupService svc = buildService(true, true);
    assertDoesNotThrow(
        () -> {
          svc.warmUp();
          Thread.sleep(2000);
        });
  }

  @Test
  @DisplayName("warmUp handles non-200 responses from chat nodes gracefully")
  void warmUpChatNon200() {
    ModelWarmupService svc = buildService(false, true);
    assertDoesNotThrow(
        () -> {
          svc.warmUp();
          Thread.sleep(2000);
        });
  }

  @Test
  @DisplayName("warmUp handles non-200 response from image node gracefully")
  void warmUpImageNon200() {
    ModelWarmupService svc = buildService(true, false);
    assertDoesNotThrow(
        () -> {
          svc.warmUp();
          Thread.sleep(2000);
        });
  }

  @Test
  @DisplayName("rewarm loads one backend's model again; a backend without a model is skipped")
  void rewarm() throws Exception {
    wireMock.stubFor(
        post(urlEqualTo("/api/chat")).willReturn(aResponse().withStatus(200).withBody("{}")));
    ModelWarmupService svc = new ModelWarmupService(backendRegistry);
    ReflectionTestUtils.setField(svc, "retryDelayMs", 10L);
    svc.rewarm(
        new BackendEntry("none", baseUrl, BackendType.OLLAMA, "fast", "", "None", "", "60s"));
    svc.rewarm(
        new BackendEntry("one", baseUrl, BackendType.OLLAMA, "fast", "", "One", "m1", "60s", 4096));
    for (int i = 0;
        i < 50 && wireMock.findAll(postRequestedFor(urlEqualTo("/api/chat"))).isEmpty();
        i++) {
      Thread.sleep(50);
    }
    wireMock.verify(
        1,
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(containing("\"model\":\"m1\""))
            .withRequestBody(containing("\"num_ctx\":4096")));
  }

  @Test
  @DisplayName("warmUp skips backends that have a blank default-model")
  void warmUpSkipsBlankDefaultModel() {
    when(backendRegistry.ollamaBackends())
        .thenReturn(
            List.of(
                // blank default-model → hits the skip branch (continue) and is never warmed
                new BackendEntry(
                    "nomodel", baseUrl, BackendType.OLLAMA, "fast", "", "No Model", "", "60s")));
    wireMock.stubFor(
        post(urlEqualTo("/api/chat")).willReturn(aResponse().withStatus(200).withBody("{}")));
    wireMock.stubFor(
        post(urlEqualTo("/api/generate")).willReturn(aResponse().withStatus(200).withBody("{}")));

    ModelWarmupService svc = new ModelWarmupService(backendRegistry);
    ReflectionTestUtils.setField(svc, "imageUrl", baseUrl);
    ReflectionTestUtils.setField(svc, "imageModel", "image-model");
    ReflectionTestUtils.setField(svc, "retryDelayMs", 10L);

    assertDoesNotThrow(
        () -> {
          svc.warmUp();
          Thread.sleep(1500);
        });
    // The blank-model backend was skipped: no /api/chat warmup request was sent.
    wireMock.verify(0, postRequestedFor(urlEqualTo("/api/chat")));
  }

  @Test
  @DisplayName("warmUp sends only one /api/chat request per unique url+model pair (dedup)")
  void warmUpDeduplicatesSameUrlAndModel() {
    when(backendRegistry.ollamaBackends())
        .thenReturn(
            List.of(
                new BackendEntry(
                    "node1",
                    baseUrl,
                    BackendType.OLLAMA,
                    "fast",
                    "",
                    "Node 1",
                    "shared-model",
                    "60s"),
                new BackendEntry(
                    "node2",
                    baseUrl,
                    BackendType.OLLAMA,
                    "plan",
                    "",
                    "Node 2",
                    "shared-model",
                    "60s")));
    wireMock.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(
                aResponse().withStatus(200).withBody("{\"message\":{\"content\":\"hi\"}}")));
    wireMock.stubFor(
        post(urlEqualTo("/api/generate"))
            .willReturn(aResponse().withStatus(200).withBody("{\"response\":\"ok\"}")));

    ModelWarmupService svc = new ModelWarmupService(backendRegistry);
    ReflectionTestUtils.setField(svc, "imageUrl", baseUrl);
    ReflectionTestUtils.setField(svc, "imageModel", "image-model");
    ReflectionTestUtils.setField(svc, "retryDelayMs", 10L);

    assertDoesNotThrow(
        () -> {
          svc.warmUp();
          Thread.sleep(2000);
        });
    wireMock.verify(1, postRequestedFor(urlEqualTo("/api/chat")));
  }

  @Test
  @DisplayName("warmUp handles connection refused gracefully (exception path)")
  void warmUpConnectionRefused() {
    String deadUrl = "http://localhost:1";
    when(backendRegistry.ollamaBackends())
        .thenReturn(
            List.of(
                new BackendEntry(
                    "dead", deadUrl, BackendType.OLLAMA, "fast", "", "Dead", "dead-model", "5s")));

    ModelWarmupService svc = new ModelWarmupService(backendRegistry);
    ReflectionTestUtils.setField(svc, "imageUrl", deadUrl);
    ReflectionTestUtils.setField(svc, "imageModel", "image-model");
    ReflectionTestUtils.setField(svc, "retryDelayMs", 10L);

    assertDoesNotThrow(
        () -> {
          svc.warmUp();
          Thread.sleep(2000);
        });
  }

  @Test
  @DisplayName("warmUp sends options.num_ctx only for backends that set one")
  void warmUpSendsNumCtxWhenSet() {
    when(backendRegistry.ollamaBackends())
        .thenReturn(
            List.of(
                new BackendEntry(
                    "ctx",
                    baseUrl,
                    BackendType.OLLAMA,
                    "plan",
                    "",
                    "Ctx",
                    "ctx-model",
                    "60s",
                    16384),
                new BackendEntry(
                    "noctx",
                    baseUrl,
                    BackendType.OLLAMA,
                    "fast",
                    "",
                    "NoCtx",
                    "plain-model",
                    "60s")));
    wireMock.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(
                aResponse().withStatus(200).withBody("{\"message\":{\"content\":\"hi\"}}")));
    wireMock.stubFor(
        post(urlEqualTo("/api/generate"))
            .willReturn(aResponse().withStatus(200).withBody("{\"response\":\"ok\"}")));

    ModelWarmupService svc = new ModelWarmupService(backendRegistry);
    ReflectionTestUtils.setField(svc, "imageUrl", baseUrl);
    ReflectionTestUtils.setField(svc, "imageModel", "image-model");
    ReflectionTestUtils.setField(svc, "retryDelayMs", 10L);

    assertDoesNotThrow(
        () -> {
          svc.warmUp();
          Thread.sleep(2000);
        });
    wireMock.verify(
        1,
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(matchingJsonPath("$.model", equalTo("ctx-model")))
            .withRequestBody(matchingJsonPath("$.options.num_ctx", equalTo("16384"))));
    wireMock.verify(
        1,
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(matchingJsonPath("$.model", equalTo("plain-model")))
            .withRequestBody(notMatching(".*num_ctx.*")));
  }
}
