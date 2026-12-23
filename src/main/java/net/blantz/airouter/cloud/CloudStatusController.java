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
package net.blantz.airouter.cloud;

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
