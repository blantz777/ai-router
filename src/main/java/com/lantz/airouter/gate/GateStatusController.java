package com.lantz.airouter.gate;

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
