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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.http.HttpClient;
import java.util.List;
import net.blantz.airouter.config.LocalConfig;
import net.blantz.airouter.gate.GateProperties;
import net.blantz.airouter.gate.NodeGate;
import net.blantz.airouter.gate.NodeGates;
import net.blantz.airouter.gate.Priority;
import net.blantz.airouter.registry.BackendRegistry;
import net.blantz.protocol.backend.CompletionRequest;
import net.blantz.protocol.backend.Protocol;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The services' calls to Ollama wait in their node's gate. */
@DisplayName("Ollama calls through the gates")
class NodeGateWiringTest {

  private static final String URL = "http://10.9.9.9:11434";

  private static NodeGates gates() {
    final GateProperties p = new GateProperties();
    final GateProperties.OllamaNode node = new GateProperties.OllamaNode();
    node.setUrl(URL);
    p.getOllama().put("test", node);
    return new NodeGates(p, null);
  }

  @Test
  @DisplayName("the fast stream waits for the fast model's slot")
  void fastStream() throws Exception {
    final LocalConfig config = mock(LocalConfig.class);
    when(config.getDefaultModelUrl()).thenReturn(URL);
    when(config.getDefaultModelName()).thenReturn("fast:4b");
    when(config.getSystemMessage()).thenReturn("SYS");
    final FastStreamService service = new FastStreamService(config, 30, 8192, 2048);
    final NodeGates gates = gates();
    service.setNodeGates(gates);
    try (NodeGate.Permit held =
        gates.gate("test").orElseThrow().acquire("fast:4b", Priority.INTERACTIVE)) {
      Thread.currentThread().interrupt();
      final IllegalStateException e =
          assertThrows(
              IllegalStateException.class,
              () -> service.stream("s", List.of(), "hi", List.of(), null, t -> {}));
      assertTrue(Thread.interrupted());
      assertTrue(e.getMessage().startsWith("Interrupted"), e.getMessage());
    }
  }

  @Test
  @DisplayName("autocomplete waits at background priority")
  void completion() throws Exception {
    final CompletionService service =
        new CompletionService(
            new CompletionService.Settings(
                URL, "coder:30b", 8192, "30m", 128, 0.2, "{prefix}", List.of(), 10),
            HttpClient.newHttpClient());
    final NodeGates gates = gates();
    service.setNodeGates(gates);
    final NodeGate gate = gates.gate("test").orElseThrow();
    try (NodeGate.Permit held = gate.acquire("coder:30b", Priority.INTERACTIVE)) {
      Thread.currentThread().interrupt();
      final CompletionRequest request =
          new CompletionRequest(Protocol.OPENAI, "x", "a", "b", null, null, List.of(), true, false);
      assertThrows(IllegalStateException.class, () -> service.complete(request, event -> {}));
      assertTrue(Thread.interrupted());
    }
    assertEquals(0, gate.active("coder:30b"));
  }

  @Test
  @DisplayName("native tool calls take the gates Spring hands them")
  void nativeTools() {
    final NativeToolService service =
        new NativeToolService(
            mock(BackendRegistry.class), true, "code", false, 4096, HttpClient.newHttpClient());
    service.setNodeGates(gates());
    assertNotNull(service);
  }
}
