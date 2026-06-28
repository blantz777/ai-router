package com.lantz.airouter.service;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("GroqVerifierService")
class GroqVerifierServiceTest {

  private WireMockServer wireMock;
  private GroqVerifierService service;
  private static final ObjectMapper MAPPER = new ObjectMapper();

  @BeforeEach
  void setUp() {
    wireMock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    wireMock.start();

    service =
        new GroqVerifierService(
            "test-key",
            "llama-3.3-70b-versatile",
            "http://localhost:" + wireMock.port() + "/openai/v1",
            Duration.ofSeconds(10),
            MAPPER,
            java.net.http.HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
  }

  @AfterEach
  void tearDown() {
    wireMock.stop();
  }

  private void stubCompletion(String content) {
    wireMock.stubFor(
        post(urlEqualTo("/openai/v1/chat/completions"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\""
                            + content
                            + "\"}}]}")));
  }

  @Test
  @DisplayName("isEnabled returns false when api-key is blank")
  void disabledWhenKeyBlank() {
    GroqVerifierService disabled =
        new GroqVerifierService(
            "",
            "llama-3.3-70b-versatile",
            "http://localhost:" + wireMock.port() + "/openai/v1",
            Duration.ofSeconds(10),
            MAPPER,
            java.net.http.HttpClient.newBuilder().build());
    assertFalse(disabled.isEnabled());
  }

  @Test
  @DisplayName("isEnabled returns true when api-key is set")
  void enabledWhenKeySet() {
    assertTrue(service.isEnabled());
  }

  @Test
  @DisplayName("verify returns VERIFIED from Groq response")
  void verifyReturnsVerified() {
    stubCompletion("VERIFIED");
    assertEquals("VERIFIED", service.verify("Question: x\n\nResponse to verify:\ny"));
    wireMock.verify(
        postRequestedFor(urlEqualTo("/openai/v1/chat/completions"))
            .withHeader("Authorization", equalTo("Bearer test-key"))
            .withRequestBody(containing("llama-3.3-70b-versatile")));
  }

  @Test
  @DisplayName("verify returns flagged claims list from Groq response")
  void verifyReturnsFlaggedClaims() {
    stubCompletion("- Claim A may be wrong\\n- Claim B is unverifiable");
    String result = service.verify("Question: x\n\nResponse to verify:\ny");
    assertTrue(result.contains("Claim A"));
  }

  @Test
  @DisplayName("correct returns rewritten response from Groq")
  void correctReturnsRewrittenResponse() {
    stubCompletion("Fixed response with qualified claims.");
    String result =
        service.correct("Original question:\nx\n\nOriginal response:\ny\n\nFlagged:\n- z");
    assertEquals("Fixed response with qualified claims.", result);
  }

  @Test
  @DisplayName("generate returns full response from Groq")
  void generateReturnsResponse() {
    stubCompletion("A thorough answer to the question.");
    String result = service.generate("What is entropy?");
    assertEquals("A thorough answer to the question.", result);
    wireMock.verify(
        postRequestedFor(urlEqualTo("/openai/v1/chat/completions"))
            .withHeader("Authorization", equalTo("Bearer test-key")));
  }

  @Test
  @DisplayName("non-200 response throws RuntimeException")
  void non200Throws() {
    wireMock.stubFor(
        post(urlEqualTo("/openai/v1/chat/completions"))
            .willReturn(aResponse().withStatus(429).withBody("{\"error\":\"rate limited\"}")));
    assertThrows(RuntimeException.class, () -> service.verify("prompt"));
  }
}
