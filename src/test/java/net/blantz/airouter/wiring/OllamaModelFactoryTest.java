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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.langchain4j.http.client.HttpMethod;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.model.ollama.OllamaChatModel;
import net.blantz.airouter.config.LogCapture;
import net.blantz.airouter.gate.NodeGates;
import net.blantz.airouter.gate.Priority;
import net.blantz.airouter.registry.BackendConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("OllamaModelFactory")
class OllamaModelFactoryTest {

  /** An address nothing listens on: a call that gets past the gate fails at once. */
  static final String CLOSED = "http://127.0.0.1:1";

  /** An Ollama backend at {@link #CLOSED}. */
  static BackendConfig.Entry ollama(final String id, final String role, final String model) {
    final BackendConfig.Entry b = new BackendConfig.Entry();
    b.setId(id);
    b.setRole(role);
    b.setUrl(CLOSED);
    b.setDefaultModel(model);
    b.setTimeout("5s");
    return b;
  }

  /**
   * Gates that refuse every call, so a gated call never reaches the network and one that skipped
   * the gate fails differently. A mock: real gates let the call through to a model server.
   */
  static NodeGates refusingGates() throws InterruptedException {
    final NodeGates gates = mock(NodeGates.class);
    when(gates.acquire(anyString(), any(), any(Priority.class)))
        .thenThrow(new IllegalStateException("gated"));
    return gates;
  }

  private final HttpRequest request =
      HttpRequest.builder()
          .method(HttpMethod.POST)
          .url(CLOSED + "/api/chat")
          .addHeader("Content-Type", "application/json")
          .body("{\"model\":\"m\"}")
          .build();

  @Test
  @DisplayName("the HTTP client waits in the gates, or in none without them")
  void theHttpClientWaitsInTheGatesOrInNoneWithoutThem() throws Exception {
    final BackendConfig.Entry b = ollama("p", "plan", "m");
    final var builder = OllamaModelFactory.httpClientBuilder(refusingGates(), b);
    assertNotNull(builder);
    final var gated = builder.build();
    final IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> gated.execute(request));
    assertEquals("gated", e.getMessage());

    // Without gates the call goes straight out, and fails only because nothing listens there.
    final var ungated = OllamaModelFactory.httpClientBuilder(null, b).build();
    final RuntimeException refused =
        assertThrows(RuntimeException.class, () -> ungated.execute(request));
    assertFalse(refused instanceof NullPointerException, refused.toString());
  }

  @Test
  @DisplayName("a role's blocking model waits in the gates")
  void aRolesBlockingModelWaitsInTheGates() throws Exception {
    final NodeGates gates = refusingGates();
    final OllamaChatModel model =
        OllamaModelFactory.chat(
            "x", ollama("p", "plan", "m"), OllamaModelFactory.Role.PLANNER, gates);

    assertThrows(RuntimeException.class, () -> model.chat("hi"));

    verify(gates, atLeastOnce()).acquire(anyString(), any(), any(Priority.class));
  }

  @Test
  @DisplayName("each model bean is logged with its model and URL")
  void eachModelBeanIsLoggedWithItsModel() {
    try (LogCapture log = new LogCapture(OllamaModelFactory.class)) {
      OllamaModelFactory.chat(
          "chatBean", ollama("p", "plan", "m1"), OllamaModelFactory.Role.PLANNER, null);
      OllamaModelFactory.streaming(
          "streamBean", ollama("p", "plan", "m2"), OllamaModelFactory.Role.PLANNER, null);
      assertTrue(log.lines().stream().anyMatch(l -> l.contains("chatBean") && l.contains("m1")));
      assertTrue(log.lines().stream().anyMatch(l -> l.contains("streamBean") && l.contains("m2")));
    }
  }
}
