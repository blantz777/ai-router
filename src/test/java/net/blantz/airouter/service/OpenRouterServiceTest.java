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
package net.blantz.airouter.service;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static net.blantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import java.time.Duration;
import java.util.List;
import net.blantz.airouter.memory.SessionMemoryStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("OpenRouterService")
class OpenRouterServiceTest {

  private WireMockServer wireMock;
  private OpenRouterService service;
  private static final ObjectMapper MAPPER = new ObjectMapper();

  @BeforeEach
  void setUp() {
    wireMock =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    wireMock.start();

    service =
        new OpenRouterService(
            "test-key",
            "vendor/model:free",
            "http://" + LOOPBACK + ":" + wireMock.port() + "/api/v1",
            16000,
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
        post(urlEqualTo("/api/v1/chat/completions"))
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
    OpenRouterService disabled =
        new OpenRouterService(
            "",
            "vendor/model:free",
            "http://" + LOOPBACK + ":" + wireMock.port() + "/api/v1",
            16000,
            Duration.ofSeconds(10),
            MAPPER,
            java.net.http.HttpClient.newBuilder().build());
    assertFalse(disabled.isEnabled());
  }

  @Test
  @DisplayName("isEnabled returns false when api-key is null")
  void disabledWhenKeyNull() {
    OpenRouterService disabled =
        new OpenRouterService(
            null,
            "vendor/model:free",
            "http://" + LOOPBACK + ":" + wireMock.port() + "/api/v1",
            16000,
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
  @DisplayName("generate returns full response from OpenRouter")
  void generateReturnsResponse() {
    stubCompletion("A thorough answer to the question.");
    String result = service.generate("What is entropy?");
    assertEquals("A thorough answer to the question.", result);
    wireMock.verify(
        postRequestedFor(urlEqualTo("/api/v1/chat/completions"))
            .withHeader("Authorization", equalTo("Bearer test-key"))
            .withRequestBody(containing("vendor/model:free")));
  }

  @Test
  @DisplayName("non-200 response throws RuntimeException")
  void non200Throws() {
    wireMock.stubFor(
        post(urlEqualTo("/api/v1/chat/completions"))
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
        postRequestedFor(urlEqualTo("/api/v1/chat/completions"))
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
        postRequestedFor(urlEqualTo("/api/v1/chat/completions"))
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
        post(urlEqualTo("/api/v1/chat/completions"))
            .willReturn(aResponse().withStatus(503).withBody("{\"error\":\"unavailable\"}")));
    assertThrows(RuntimeException.class, () -> service.generate("question", "sess-err"));
  }

  @Test
  @DisplayName("request sends the configured max_tokens")
  void requestSendsMaxTokens() {
    stubCompletion("ok");
    service.generate("Hello");
    wireMock.verify(
        postRequestedFor(urlEqualTo("/api/v1/chat/completions"))
            .withRequestBody(matchingJsonPath("$.max_tokens", equalTo("16000"))));
  }

  @Test
  @DisplayName("empty content (reasoning used up max_tokens) throws with the finish_reason")
  void emptyContentThrows() {
    wireMock.stubFor(
        post(urlEqualTo("/api/v1/chat/completions"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        "{\"choices\":[{\"finish_reason\":\"length\","
                            + "\"message\":{\"role\":\"assistant\",\"content\":null}}]}")));
    RuntimeException ex = assertThrows(RuntimeException.class, () -> service.generate("x"));
    assertTrue(ex.getMessage().contains("stop_reason=length"));
  }

  @Test
  @DisplayName("missing choices throws with an unknown finish_reason")
  void missingChoicesThrows() {
    wireMock.stubFor(
        post(urlEqualTo("/api/v1/chat/completions"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody("{}")));
    RuntimeException ex = assertThrows(RuntimeException.class, () -> service.generate("x"));
    assertTrue(ex.getMessage().contains("stop_reason=unknown"));
  }

  @Test
  @DisplayName("timeout and malformed body are errors")
  void timeoutAndMalformed() {
    wireMock.stubFor(
        post(urlPathMatching(".*/chat/completions"))
            .willReturn(okJson("{\"choices\":[]}").withFixedDelay(2000)));
    OpenRouterService slow =
        new OpenRouterService(
            "test-key",
            "gemini",
            "http://" + LOOPBACK + ":" + wireMock.port() + "/api/v1",
            100,
            Duration.ofMillis(300),
            MAPPER,
            java.net.http.HttpClient.newBuilder().build());
    RuntimeException ex = assertThrows(RuntimeException.class, () -> slow.generate("q"));
    assertTrue(ex.getMessage().startsWith("OpenRouter API error (timed out"), ex.getMessage());

    wireMock.resetAll();
    wireMock.stubFor(post(urlPathMatching(".*/chat/completions")).willReturn(okJson("nope")));
    assertEquals(
        "OpenRouter API error (malformed response body)",
        assertThrows(RuntimeException.class, () -> service.generate("q")).getMessage());
  }

  @Test
  @DisplayName("the cloud gate: blocked while cloud calls are off; a LAN endpoint still answers")
  void cloudGate(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
    assertFalse(service.isBlocked(), "no gate: never blocked");
    final net.blantz.airouter.cloud.CloudProperties props =
        new net.blantz.airouter.cloud.CloudProperties();
    props.setLogFile(dir.resolve("cloud.jsonl").toString());
    service.setCloudGate(new net.blantz.airouter.cloud.CloudGate(props, MAPPER));
    assertTrue(service.isBlocked());
    props.setEnabled(true);
    assertFalse(service.isBlocked());
    props.setEnabled(false);
    stubCompletion("lan answer");
    assertEquals("lan answer", service.generate("q"), "the test server is on loopback");
  }

  @Test
  @DisplayName("as a chain member: its names, and a model the chain names instead of its own")
  void chainMember() {
    stubCompletion("checked");
    assertAll(
        () -> assertEquals("openrouter", service.key()),
        () -> assertEquals("OpenRouter", service.label()),
        () -> assertEquals("OpenRouter API", service.providerName()),
        () -> assertEquals("vendor/model:free", service.model()));

    assertEquals("checked", service.instruct("other/model", "Be strict.", "Check this.", 300));
    wireMock.verify(
        postRequestedFor(urlPathMatching(".*/chat/completions"))
            .withRequestBody(matchingJsonPath("$.model", equalTo("other/model")))
            .withRequestBody(matchingJsonPath("$.max_tokens", equalTo("16000")))
            .withRequestBody(matchingJsonPath("$.messages[0].content", equalTo("Be strict.")))
            .withRequestBody(matchingJsonPath("$.messages[1].content", equalTo("Check this."))));

    assertEquals("checked", service.instruct(null, "Be strict.", "Check this.", 20000));
    wireMock.verify(
        postRequestedFor(urlPathMatching(".*/chat/completions"))
            .withRequestBody(matchingJsonPath("$.model", equalTo("vendor/model:free")))
            .withRequestBody(matchingJsonPath("$.max_tokens", equalTo("20000"))));

    assertEquals("checked", service.generate("other/model", "q", null));
    assertEquals("checked", service.generate(null, "q", null));
    wireMock.verify(
        2,
        postRequestedFor(urlPathMatching(".*/chat/completions"))
            .withRequestBody(matchingJsonPath("$.model", equalTo("other/model"))));
  }

  @Test
  @DisplayName("data-collection: sent as provider.data_collection when set, left out when blank")
  void dataCollection() {
    stubCompletion("ok");
    service.generate("q");
    wireMock.verify(
        postRequestedFor(urlPathMatching(".*/chat/completions"))
            .withRequestBody(notMatching(".*data_collection.*")));

    wireMock.resetRequests();
    service.setDataCollection(" deny ");
    service.generate("q");
    wireMock.verify(
        postRequestedFor(urlPathMatching(".*/chat/completions"))
            .withRequestBody(matchingJsonPath("$.provider.data_collection", equalTo("deny"))));

    wireMock.resetRequests();
    service.setDataCollection(null);
    service.generate("q");
    wireMock.verify(
        postRequestedFor(urlPathMatching(".*/chat/completions"))
            .withRequestBody(notMatching(".*data_collection.*")));
  }
}
