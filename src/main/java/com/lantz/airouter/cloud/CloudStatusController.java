package com.lantz.airouter.cloud;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** {@code GET /api/cloud/status}: the privacy switch, today's spend and the latest cloud calls. */
@RestController
public class CloudStatusController {

  private final CloudGate gate;

  /**
   * Creates the controller.
   *
   * @param gate the cloud gate
   */
  public CloudStatusController(final CloudGate gate) {
    this.gate = gate;
  }

  /**
   * The gate's state.
   *
   * @return the status
   */
  @GetMapping("/api/cloud/status")
  public CloudGate.Status status() {
    return gate.status();
  }
}
