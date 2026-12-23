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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import net.blantz.airouter.config.LogCapture;
import net.blantz.airouter.provider.ProxyService;
import net.blantz.airouter.registry.BackendEntry;
import net.blantz.airouter.registry.BackendRegistry;
import net.blantz.airouter.registry.BackendType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("AppleRouteHandler")
class AppleRouteHandlerTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final BackendRegistry registry = mock(BackendRegistry.class);
  private final ProxyService proxy = mock(ProxyService.class);
  private final AppleRouteHandler handler = new AppleRouteHandler(registry, proxy);

  private final BackendEntry defiant = apple("apple-defiant", 4096);
  private final BackendEntry shuttle = apple("apple-shuttle", 8192);

  private static BackendEntry apple(String id, int contextTokens) {
    return new BackendEntry(
        id,
        "http://" + id + ":1976",
        BackendType.OPENAI,
        "apple",
        "",
        id,
        "system",
        "60s",
        0,
        contextTokens,
        List.of("system"));
  }

  private static ObjectNode request(String model, String text) {
    ObjectNode body = MAPPER.createObjectNode().put("model", model);
    body.putArray("messages").addObject().put("role", "user").put("content", text);
    return body;
  }

  private static JsonNode reply(String content) {
    ObjectNode r = MAPPER.createObjectNode();
    r.putArray("choices").addObject().putObject("message").put("content", content);
    return r;
  }

  @BeforeEach
  void backends() {
    when(registry.findAllByRole("apple")).thenReturn(List.of(defiant, shuttle));
  }

  @Test
  @DisplayName("role, label, and only the apple aliases pass through")
  void onlyAppleAliases() {
    assertThat(handler.role()).isEqualTo(Role.APPLE);
    assertThat(handler.label()).contains("Apple");
    assertThat(handler.passthrough(request("vision", "hi"), "vision")).isEmpty();
    assertThat(handler.passthrough(request("x", "hi"), null)).isEmpty();
  }

  @Test
  @DisplayName("a short request goes to the first backend it fits: defiant")
  void shortRequest_defiant() {
    ObjectNode body = request("apple", "Title this: how do I bake bread?");
    when(proxy.forwardRawChat(body, defiant, "system")).thenReturn(reply("Baking Bread"));
    assertThat(handler.passthrough(body, "apple")).contains(reply("Baking Bread"));
    verify(proxy, never()).forwardRawChat(any(), eq(shuttle), any());
  }

  @Test
  @DisplayName("a request too long for 4K goes to shuttle's 8K window")
  void longRequest_shuttle() {
    ObjectNode body = request("apple", "word ".repeat(3000)); // ~15000 bytes ≈ 4700 tokens
    when(proxy.forwardRawChat(body, shuttle, "system")).thenReturn(reply("Long"));
    assertThat(handler.passthrough(body, "apple")).contains(reply("Long"));
    verify(proxy, never()).forwardRawChat(any(), eq(defiant), any());
  }

  @Test
  @DisplayName("apple-advanced asks for the larger model first, defiant as its fallback")
  void advanced_shuttleFirst() {
    ObjectNode body = request("apple-advanced", "Summarize: a short chat");
    when(proxy.forwardRawChat(body, shuttle, "system"))
        .thenThrow(new IllegalStateException("connection refused"));
    when(proxy.forwardRawChat(body, defiant, "system")).thenReturn(reply("Summary"));
    assertThat(handler.passthrough(body, "apple-advanced")).contains(reply("Summary"));
    verify(registry).markUnhealthy("apple-shuttle");
  }

  @Test
  @DisplayName("the reply reserve counts: max_tokens is added to the prompt's estimate")
  void maxTokensCounts() {
    ObjectNode body = request("apple", "short").put("max_tokens", 5000);
    when(proxy.forwardRawChat(body, shuttle, "system")).thenReturn(reply("ok"));
    assertThat(handler.passthrough(body, "apple")).contains(reply("ok"));
    assertThat(AppleRouteHandler.estimatedTokens(body)).isGreaterThan(5000);
    // Text in content parts counts; images don't add text.
    ObjectNode parts = MAPPER.createObjectNode();
    var content = parts.putArray("messages").addObject().putArray("content");
    content.addObject().put("type", "text").put("text", "x".repeat(3200));
    content.addObject().put("type", "image_url").putObject("image_url").put("url", "data:…");
    assertThat(AppleRouteHandler.estimatedTokens(parts))
        .isEqualTo(1000 + AppleRouteHandler.REPLY_RESERVE_TOKENS);
  }

  @Test
  @DisplayName("content that is neither text nor parts adds no bytes to the estimate")
  void aNumberAsContentCountsNothing() {
    ObjectNode body = MAPPER.createObjectNode();
    body.putArray("messages").addObject().put("content", 123456789012L);
    assertThat(AppleRouteHandler.estimatedTokens(body))
        .isEqualTo(AppleRouteHandler.REPLY_RESERVE_TOKENS);
  }

  @Test
  @DisplayName("the log line says [advanced] only for apple-advanced")
  void theLogMarksTheAdvancedAlias() {
    when(proxy.forwardRawChat(any(), any(), any())).thenReturn(reply("ok"));
    try (LogCapture log = new LogCapture(AppleRouteHandler.class)) {
      handler.passthrough(request("apple", "hi"), "apple");
      handler.passthrough(request("apple-advanced", "hi"), "apple-advanced");
      assertThat(log.lines())
          .filteredOn(l -> l.startsWith("Apple: ~"))
          .satisfiesExactly(
              plain -> assertThat(plain).endsWith("context)"),
              advanced -> assertThat(advanced).endsWith("context) [advanced]"));
    }
  }

  @Test
  @DisplayName("too long for every backend → a clear error, no call")
  void tooLongForAll() {
    ObjectNode body = request("apple", "word ".repeat(9000));
    assertThatThrownBy(() -> handler.passthrough(body, "apple"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("too long for the Apple model")
        .hasMessageContaining("8192");
    verify(proxy, never()).forwardRawChat(any(), any(), any());
  }

  @Test
  @DisplayName("a backend with no known context size takes any request")
  void aBackendOfUnknownContextSizeTakesAnyRequest() {
    BackendEntry unknown = apple("apple-unknown", 0);
    when(registry.findAllByRole("apple")).thenReturn(List.of(unknown));
    ObjectNode body = request("apple", "word ".repeat(9000)).put("max_tokens", 512);
    when(proxy.forwardRawChat(body, unknown, "system")).thenReturn(reply("ok"));
    assertThat(handler.passthrough(body, "apple")).contains(reply("ok"));
  }

  @Test
  @DisplayName("a request exactly the context size fits; one token more doesn't")
  void aRequestExactlyTheContextSizeFits() {
    BackendEntry small = apple("apple-small", 100);
    when(registry.findAllByRole("apple")).thenReturn(List.of(small));
    // 32 bytes of text is 10 tokens; with 90 for the reply that is exactly 100.
    ObjectNode exact = request("apple", "x".repeat(32)).put("max_tokens", 90);
    assertThat(AppleRouteHandler.estimatedTokens(exact)).isEqualTo(100);
    when(proxy.forwardRawChat(exact, small, "system")).thenReturn(reply("fits"));
    assertThat(handler.passthrough(exact, "apple")).contains(reply("fits"));

    ObjectNode over = request("apple", "x".repeat(32)).put("max_tokens", 91);
    assertThatThrownBy(() -> handler.passthrough(over, "apple"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("101 tokens");
  }

  @Test
  @DisplayName("no healthy Apple backend → a clear error")
  void noBackend() {
    when(registry.findAllByRole("apple")).thenReturn(List.of());
    assertThatThrownBy(() -> handler.passthrough(request("apple", "hi"), "apple"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("No healthy Apple model backend");
  }

  @Test
  @DisplayName("every backend fails → the last failure is thrown, each marked unhealthy")
  void allFail() {
    ObjectNode body = request("apple", "hi");
    when(proxy.forwardRawChat(body, defiant, "system")).thenThrow(new IllegalStateException("a"));
    when(proxy.forwardRawChat(body, shuttle, "system")).thenThrow(new IllegalStateException("b"));
    assertThatThrownBy(() -> handler.passthrough(body, "apple")).hasMessage("b");
    verify(registry).markUnhealthy("apple-defiant");
    verify(registry).markUnhealthy("apple-shuttle");
  }

  @Test
  @DisplayName("a guardrail refusal is answered as content_filter; no backend is marked or retried")
  void guardrailRefusal() {
    ObjectNode body = request("apple", "a news item");
    when(registry.findAllByRole("apple")).thenReturn(List.of(defiant, shuttle));
    when(proxy.forwardRawChat(body, defiant, "system"))
        .thenThrow(
            new IllegalStateException(
                "Raw chat passthrough to 'apple-defiant' error (HTTP 500: The model's safety"
                    + " guardrails were triggered.)"));

    JsonNode answer = handler.passthrough(body, "apple").orElseThrow();

    assertThat(answer.path("choices").path(0).path("finish_reason").asText())
        .isEqualTo("content_filter");
    assertThat(answer.path("choices").path(0).path("message").path("content").asText()).isEmpty();
    verify(registry, never()).markUnhealthy(any());
    verify(proxy, never()).forwardRawChat(body, shuttle, "system");

    // The next request goes through as usual.
    ObjectNode next = request("apple", "another");
    when(proxy.forwardRawChat(next, defiant, "system")).thenReturn(reply("ok"));
    assertThat(handler.passthrough(next, "apple").orElseThrow().toString()).contains("ok");
  }

  @Test
  @DisplayName("a refusal found in the cause chain counts; a text-only protocol gets a note")
  void guardrailRefusal_causeAndTextProtocol() {
    assertThat(
            AppleRouteHandler.refused(
                new RuntimeException("wrapped", new IllegalStateException("Safety guardrails"))))
        .isTrue();
    assertThat(AppleRouteHandler.refused(new RuntimeException((String) null))).isFalse();
    when(registry.findAllByRole("apple")).thenReturn(List.of(defiant));
    when(proxy.forwardRawChat(any(), eq(defiant), eq("system")))
        .thenThrow(new IllegalStateException("HTTP 500: The model's safety guardrails were"));
    RouteDecision decision = mock(RouteDecision.class);
    when(decision.modelHint()).thenReturn("apple");
    assertThat(handler.answer(decision, "sid", "x")).isEqualTo(AppleRouteHandler.REFUSAL_NOTE);
  }

  @Test
  @DisplayName("one error never marks the role's last healthy backend unhealthy")
  void lastHealthyBackendStays() {
    ObjectNode body = request("apple", "hi");
    when(registry.findAllByRole("apple"))
        .thenReturn(List.of(defiant, shuttle), List.of(defiant, shuttle), List.of(shuttle));
    when(proxy.forwardRawChat(body, defiant, "system")).thenThrow(new IllegalStateException("a"));
    when(proxy.forwardRawChat(body, shuttle, "system")).thenThrow(new IllegalStateException("b"));
    assertThatThrownBy(() -> handler.passthrough(body, "apple")).hasMessage("b");
    verify(registry).markUnhealthy("apple-defiant");
    verify(registry, never()).markUnhealthy("apple-shuttle");
  }

  @Test
  @DisplayName("a text-only protocol's prompt is sent as one user message; the answer is its text")
  void answer_plainPrompt() {
    when(proxy.forwardRawChat(any(), eq(defiant), eq("system"))).thenReturn(reply("Hello"));
    RouteDecision decision = mock(RouteDecision.class);
    when(decision.modelHint()).thenReturn("apple");
    assertThat(handler.answer(decision, "sid", "Say hello")).isEqualTo("Hello");
  }
}
