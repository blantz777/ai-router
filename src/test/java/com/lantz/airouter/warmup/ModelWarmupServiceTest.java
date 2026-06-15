package com.lantz.airouter.warmup;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.when;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.lantz.airouter.registry.BackendConfig;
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
    wireMock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    wireMock.start();
    baseUrl = "http://localhost:" + wireMock.port();
  }

  @AfterEach
  void tearDown() {
    wireMock.stop();
  }

  private ModelWarmupService buildService(boolean chatOk, boolean generateOk) {
    List<BackendConfig> backends =
        List.of(
            new BackendConfig(
                "fast", baseUrl, BackendType.OLLAMA, "fast", "", "Fast", "fast-model", "60s"),
            new BackendConfig(
                "macpro",
                baseUrl,
                BackendType.OLLAMA,
                "plan",
                "",
                "Mac Pro",
                "macpro-model",
                "180s"),
            new BackendConfig(
                "mini1", baseUrl, BackendType.OLLAMA, "code", "", "Mini 1", "mini1-model", "180s"),
            new BackendConfig(
                "mini2", baseUrl, BackendType.OLLAMA, "review", "", "Mini 2", "mini2-model", "60s"),
            new BackendConfig(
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
  @DisplayName("warmUp skips backends that have a blank default-model")
  void warmUpSkipsBlankDefaultModel() {
    when(backendRegistry.ollamaBackends())
        .thenReturn(
            List.of(
                // blank default-model → hits the skip branch (continue) and is never warmed
                new BackendConfig(
                    "nomodel", baseUrl, BackendType.OLLAMA, "fast", "", "No Model", "", "60s")));
    wireMock.stubFor(
        post(urlEqualTo("/api/chat")).willReturn(aResponse().withStatus(200).withBody("{}")));
    wireMock.stubFor(
        post(urlEqualTo("/api/generate")).willReturn(aResponse().withStatus(200).withBody("{}")));

    ModelWarmupService svc = new ModelWarmupService(backendRegistry);
    ReflectionTestUtils.setField(svc, "imageUrl", baseUrl);
    ReflectionTestUtils.setField(svc, "imageModel", "image-model");

    assertDoesNotThrow(
        () -> {
          svc.warmUp();
          Thread.sleep(1500);
        });
    // The blank-model backend was skipped: no /api/chat warmup request was sent.
    wireMock.verify(0, postRequestedFor(urlEqualTo("/api/chat")));
  }

  @Test
  @DisplayName("warmUp handles connection refused gracefully (exception path)")
  void warmUpConnectionRefused() {
    String deadUrl = "http://localhost:1";
    when(backendRegistry.ollamaBackends())
        .thenReturn(
            List.of(
                new BackendConfig(
                    "dead", deadUrl, BackendType.OLLAMA, "fast", "", "Dead", "dead-model", "5s")));

    ModelWarmupService svc = new ModelWarmupService(backendRegistry);
    ReflectionTestUtils.setField(svc, "imageUrl", deadUrl);
    ReflectionTestUtils.setField(svc, "imageModel", "image-model");

    assertDoesNotThrow(
        () -> {
          svc.warmUp();
          Thread.sleep(2000);
        });
  }
}
