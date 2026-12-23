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
package net.blantz.airouter.gate;

import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /api/gates}: each node's gate (slots, in flight, each model's line) for the dashboard.
 */
@RestController
public class GateStatusController {

  private final NodeGates gates;

  /**
   * Creates the controller.
   *
   * @param gates the gates
   */
  public GateStatusController(final NodeGates gates) {
    this.gates = gates;
  }

  /**
   * Every node's gate.
   *
   * @return one snapshot per node
   */
  @GetMapping(value = "/api/gates", produces = MediaType.APPLICATION_JSON_VALUE)
  public List<NodeGate.Snapshot> gates() {
    return gates.snapshot();
  }
}
