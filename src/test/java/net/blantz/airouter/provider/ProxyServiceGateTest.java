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
package net.blantz.airouter.provider;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import net.blantz.airouter.gate.GateProperties;
import net.blantz.airouter.gate.NodeGate;
import net.blantz.airouter.gate.NodeGates;
import net.blantz.airouter.gate.Priority;
import net.blantz.airouter.registry.BackendEntry;
import net.blantz.airouter.registry.BackendType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** ProxyService's calls to an Ollama node wait in its gate (here: a full slot, interrupted). */
@DisplayName("ProxyService through the gates")
class ProxyServiceGateTest {

  private static final String URL = "http://10.9.9.9:11434";

  private final ProxyService proxy = new ProxyService();
  private NodeGate gate;
  private NodeGate.Permit held;
  private final BackendEntry backend =
      new BackendEntry("vision", URL, BackendType.OLLAMA, "vision", "", "V", "vis:1", "5s");

  @BeforeEach
  void setUp() throws Exception {
    final GateProperties p = new GateProperties();
    final GateProperties.OllamaNode node = new GateProperties.OllamaNode();
    node.setUrl(URL);
    p.getOllama().put("test", node);
    final NodeGates gates = new NodeGates(p, null);
    proxy.setNodeGates(gates);
    gate = gates.gate("test").orElseThrow();
    held = gate.acquire("vis:1", Priority.INTERACTIVE);
    Thread.currentThread().interrupt();
  }

  @AfterEach
  void tearDown() {
    Thread.interrupted();
    held.close();
  }

  private static ObjectNode body() {
    return new ObjectMapper().createObjectNode().put("model", "vision");
  }

  @Test
  @DisplayName("a plain Ollama forward waits for its model")
  void forward() {
    assertThrows(IllegalStateException.class, () -> proxy.forward("hi", backend, "vis:1", "s"));
    assertTrue(Thread.currentThread().isInterrupted());
  }

  @Test
  @DisplayName("the vision passthrough waits at vision priority")
  void vision() {
    assertThrows(IllegalStateException.class, () -> proxy.forwardRawOpenAi(body(), backend));
  }

  @Test
  @DisplayName("a raw chat to a node waits too")
  void rawChat() {
    assertThrows(IllegalStateException.class, () -> proxy.forwardRawChat(body(), backend, "vis:1"));
  }
}
