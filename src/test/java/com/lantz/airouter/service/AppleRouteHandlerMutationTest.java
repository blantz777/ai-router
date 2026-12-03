package com.lantz.airouter.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.provider.ProxyService;
import com.lantz.airouter.registry.BackendEntry;
import com.lantz.airouter.registry.BackendRegistry;
import com.lantz.airouter.registry.BackendType;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("AppleRouteHandler (context-window fit)")
class AppleRouteHandlerMutationTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final BackendRegistry registry = mock(BackendRegistry.class);
  private final ProxyService proxy = mock(ProxyService.class);
  private final AppleRouteHandler handler = new AppleRouteHandler(registry, proxy);

  private static BackendEntry apple(final String id, final int contextTokens) {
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

  private static ObjectNode request(final String text, final int maxTokens) {
    final ObjectNode body = MAPPER.createObjectNode().put("model", "apple");
    body.putArray("messages").addObject().put("role", "user").put("content", text);
    body.put("max_tokens", maxTokens);
    return body;
  }

  private static JsonNode reply(final String content) {
    final ObjectNode r = MAPPER.createObjectNode();
    r.putArray("choices").addObject().putObject("message").put("content", content);
    return r;
  }

  @Test
  @DisplayName("a backend with no known context size takes any request")
  void unknownContextFitsAll() {
    final BackendEntry unknown = apple("apple-unknown", 0);
    when(registry.findAllByRole("apple")).thenReturn(List.of(unknown));
    final ObjectNode body = request("word ".repeat(9000), 512);
    when(proxy.forwardRawChat(body, unknown, "system")).thenReturn(reply("ok"));
    assertThat(handler.passthrough(body, "apple")).contains(reply("ok"));
  }

  @Test
  @DisplayName("a request exactly the context size fits; one token more doesn't")
  void exactFit() {
    // 32 bytes = 10 tokens, plus max_tokens 90: exactly 100.
    final ObjectNode exact = request("x".repeat(32), 90);
    assertThat(AppleRouteHandler.estimatedTokens(exact)).isEqualTo(100);
    final BackendEntry small = apple("apple-small", 100);
    when(registry.findAllByRole("apple")).thenReturn(List.of(small));
    when(proxy.forwardRawChat(exact, small, "system")).thenReturn(reply("fits"));
    assertThat(handler.passthrough(exact, "apple")).contains(reply("fits"));

    final ObjectNode over = request("x".repeat(32), 91);
    assertThatThrownBy(() -> handler.passthrough(over, "apple"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("101 tokens");
  }
}
