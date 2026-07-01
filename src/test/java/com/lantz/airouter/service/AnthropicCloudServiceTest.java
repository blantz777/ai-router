package com.lantz.airouter.service;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.lantz.airouter.memory.SessionMemoryStore;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("AnthropicCloudService")
class AnthropicCloudServiceTest {

  private WireMockServer wireMock;
  private AnthropicCloudService service;
  private static final ObjectMapper MAPPER = new ObjectMapper();

  @BeforeEach
  void setUp() {
    wireMock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    wireMock.start();

    service =
        new AnthropicCloudService(
            "test-key",
            "claude-sonnet-5",
            "http://localhost:" + wireMock.port(),
            4096,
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
        post(urlEqualTo("/v1/messages"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody("{\"content\":[{\"type\":\"text\",\"text\":\"" + content + "\"}]}")));
  }

  @Test
  @DisplayName("isEnabled returns false when api-key is blank")
  void disabledWhenKeyBlank() {
    AnthropicCloudService disabled =
        new AnthropicCloudService(
            "",
            "claude-sonnet-5",
            "http://localhost:" + wireMock.port(),
            4096,
            Duration.ofSeconds(10),
            MAPPER,
            java.net.http.HttpClient.newBuilder().build());
    assertFalse(disabled.isEnabled());
  }

  @Test
  @DisplayName("isEnabled returns false when api-key is null")
  void disabledWhenKeyNull() {
    AnthropicCloudService disabled =
        new AnthropicCloudService(
            null,
            "claude-sonnet-5",
            "http://localhost:" + wireMock.port(),
            4096,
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
  @DisplayName("generate returns full response from Anthropic")
  void generateReturnsResponse() {
    stubCompletion("A thorough answer to the question.");
    String result = service.generate("What is entropy?");
    assertEquals("A thorough answer to the question.", result);
    wireMock.verify(
        postRequestedFor(urlEqualTo("/v1/messages"))
            .withHeader("x-api-key", equalTo("test-key"))
            .withHeader("anthropic-version", equalTo("2023-06-01"))
            .withRequestBody(containing("claude-sonnet-5")));
  }

  @Test
  @DisplayName("non-200 response throws RuntimeException")
  void non200Throws() {
    wireMock.stubFor(
        post(urlEqualTo("/v1/messages"))
            .willReturn(aResponse().withStatus(429).withBody("{\"error\":\"rate limited\"}")));
    assertThrows(RuntimeException.class, () -> service.generate("prompt"));
  }

  @Test
  @DisplayName("generate(prompt, sid) with empty history calls API and stores result")
  void generateWithSidEmptyHistory() {
    SessionMemoryStore store = new SessionMemoryStore(30);
    service.setSessionMemoryStore(store);
    stubCompletion("Answer with no history.");

    String result = service.generate("What is gravity?", "sess-1");

    assertEquals("Answer with no history.", result);
    List<ChatMessage> stored = store.getMessages("sess-1");
    assertEquals(2, stored.size());
    assertEquals("What is gravity?", ((UserMessage) stored.get(0)).singleText());
    assertEquals("Answer with no history.", ((AiMessage) stored.get(1)).text());
  }

  @Test
  @DisplayName("generate(prompt, sid) with prior history includes history in request")
  void generateWithSidIncludesHistory() {
    SessionMemoryStore store = new SessionMemoryStore(30);
    store.updateMessages("sess-2", List.of(UserMessage.from("Hello"), AiMessage.from("Hi there!")));
    service.setSessionMemoryStore(store);
    stubCompletion("Follow-up answer.");

    String result = service.generate("Follow-up question", "sess-2");

    assertEquals("Follow-up answer.", result);
    wireMock.verify(
        postRequestedFor(urlEqualTo("/v1/messages"))
            .withRequestBody(containing("Hello"))
            .withRequestBody(containing("Hi there!"))
            .withRequestBody(containing("Follow-up question")));
    assertEquals(4, store.getMessages("sess-2").size());
  }

  @Test
  @DisplayName("generate(prompt, sid) with null store falls back to stateless call")
  void generateWithSidNullStore() {
    stubCompletion("Stateless answer.");
    String result = service.generate("What is light?", "sess-3");
    assertEquals("Stateless answer.", result);
  }

  @Test
  @DisplayName("generate(prompt, sid) skips non-user/non-ai history message types")
  void generateWithSidSkipsSystemMessages() {
    SessionMemoryStore store = new SessionMemoryStore(30);
    store.updateMessages(
        "sess-4",
        List.of(
            SystemMessage.from("Ignore this system message"),
            UserMessage.from("Prior user turn"),
            AiMessage.from("Prior ai turn")));
    service.setSessionMemoryStore(store);
    stubCompletion("Answer skipping system.");

    String result = service.generate("Next question", "sess-4");

    assertEquals("Answer skipping system.", result);
    wireMock.verify(
        postRequestedFor(urlEqualTo("/v1/messages"))
            .withRequestBody(containing("Prior user turn"))
            .withRequestBody(containing("Prior ai turn"))
            .withRequestBody(containing("Next question")));
  }

  @Test
  @DisplayName("generate(prompt, sid) non-200 rethrows RuntimeException")
  void generateWithSidNon200Throws() {
    SessionMemoryStore store = new SessionMemoryStore(30);
    service.setSessionMemoryStore(store);
    wireMock.stubFor(
        post(urlEqualTo("/v1/messages"))
            .willReturn(aResponse().withStatus(503).withBody("{\"error\":\"unavailable\"}")));
    assertThrows(RuntimeException.class, () -> service.generate("question", "sess-err"));
  }
}
