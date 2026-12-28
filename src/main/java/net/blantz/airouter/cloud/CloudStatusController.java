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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** {@code GET /api/cloud/status}: the privacy switch, today's spend and the latest cloud calls. */
@RestController
public class CloudStatusController {

  private final CloudGate gate;
  private final CloudChain chain;

  /**
   * Creates the controller.
   *
   * @param gate the cloud gate
   * @param chain the cloud chains
   */
  public CloudStatusController(final CloudGate gate, final CloudChain chain) {
    this.gate = gate;
    this.chain = chain;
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

  /**
   * The verify and escalate chains: each member in order and whether it would be asked now (no key,
   * parked, free allowance used).
   *
   * @return the members by chain
   */
  @GetMapping("/api/cloud/chains")
  public Map<String, List<CloudChain.MemberState>> chains() {
    final Map<String, List<CloudChain.MemberState>> chains = new LinkedHashMap<>();
    chains.put("verify", chain.state(chain.verifyChain()));
    chains.put("escalate", chain.state(chain.escalateChain()));
    return chains;
  }
}
