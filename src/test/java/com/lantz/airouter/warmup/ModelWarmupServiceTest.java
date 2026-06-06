package com.lantz.airouter.warmup;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

@DisplayName("ModelWarmupService")
class ModelWarmupServiceTest {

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
        ModelWarmupService svc = new ModelWarmupService();

        // Inject all @Value fields
        ReflectionTestUtils.setField(svc, "fastUrl",    baseUrl);
        ReflectionTestUtils.setField(svc, "fastModel",  "fast-model");
        ReflectionTestUtils.setField(svc, "macProUrl",  baseUrl);
        ReflectionTestUtils.setField(svc, "macProModel","macpro-model");
        ReflectionTestUtils.setField(svc, "mini1Url",   baseUrl);
        ReflectionTestUtils.setField(svc, "mini1Model", "mini1-model");
        ReflectionTestUtils.setField(svc, "mini2Url",   baseUrl);
        ReflectionTestUtils.setField(svc, "mini2Model", "mini2-model");
        ReflectionTestUtils.setField(svc, "mini3Url",   baseUrl);
        ReflectionTestUtils.setField(svc, "mini3Model", "mini3-model");
        ReflectionTestUtils.setField(svc, "imageUrl",   baseUrl);
        ReflectionTestUtils.setField(svc, "imageModel", "image-model");

        // Stub /api/chat
        if (chatOk) {
            wireMock.stubFor(post(urlEqualTo("/api/chat"))
                    .willReturn(aResponse().withStatus(200).withBody("{\"message\":{\"content\":\"hi\"}}")));
        } else {
            wireMock.stubFor(post(urlEqualTo("/api/chat"))
                    .willReturn(aResponse().withStatus(500).withBody("internal error")));
        }

        // Stub /api/generate
        if (generateOk) {
            wireMock.stubFor(post(urlEqualTo("/api/generate"))
                    .willReturn(aResponse().withStatus(200).withBody("{\"response\":\"ok\"}")));
        } else {
            wireMock.stubFor(post(urlEqualTo("/api/generate"))
                    .willReturn(aResponse().withStatus(503).withBody("service unavailable")));
        }

        return svc;
    }

    @Test
    @DisplayName("warmUp completes with 200 OK from all nodes")
    void warmUpSuccess() {
        ModelWarmupService svc = buildService(true, true);
        assertDoesNotThrow(() -> {
            svc.warmUp();
            // Give async tasks a moment to complete
            Thread.sleep(2000);
        });
    }

    @Test
    @DisplayName("warmUp handles non-200 responses from chat nodes gracefully")
    void warmUpChatNon200() {
        ModelWarmupService svc = buildService(false, true);
        assertDoesNotThrow(() -> {
            svc.warmUp();
            Thread.sleep(2000);
        });
    }

    @Test
    @DisplayName("warmUp handles non-200 response from image node gracefully")
    void warmUpImageNon200() {
        ModelWarmupService svc = buildService(true, false);
        assertDoesNotThrow(() -> {
            svc.warmUp();
            Thread.sleep(2000);
        });
    }

    @Test
    @DisplayName("warmUp handles connection refused gracefully (exception path)")
    void warmUpConnectionRefused() {
        // Use a port that is not listening so HTTP client throws an exception
        ModelWarmupService svc = new ModelWarmupService();
        String deadUrl = "http://localhost:1"; // port 1 always refused
        ReflectionTestUtils.setField(svc, "fastUrl",    deadUrl);
        ReflectionTestUtils.setField(svc, "fastModel",  "fast-model");
        ReflectionTestUtils.setField(svc, "macProUrl",  deadUrl);
        ReflectionTestUtils.setField(svc, "macProModel","macpro-model");
        ReflectionTestUtils.setField(svc, "mini1Url",   deadUrl);
        ReflectionTestUtils.setField(svc, "mini1Model", "mini1-model");
        ReflectionTestUtils.setField(svc, "mini2Url",   deadUrl);
        ReflectionTestUtils.setField(svc, "mini2Model", "mini2-model");
        ReflectionTestUtils.setField(svc, "mini3Url",   deadUrl);
        ReflectionTestUtils.setField(svc, "mini3Model", "mini3-model");
        ReflectionTestUtils.setField(svc, "imageUrl",   deadUrl);
        ReflectionTestUtils.setField(svc, "imageModel", "image-model");

        assertDoesNotThrow(() -> {
            svc.warmUp();
            Thread.sleep(2000);
        });
    }
}
