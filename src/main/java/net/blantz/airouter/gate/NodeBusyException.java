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

import java.io.Serial;
import java.time.Duration;

/** A request waited {@code max-wait} for a model on a node and gave up: the node is busy. */
public class NodeBusyException extends RuntimeException {

  @Serial private static final long serialVersionUID = 1L;

  private final String node;
  private final String model;
  private final int waiting;

  /**
   * Creates the exception.
   *
   * @param node the node id
   * @param model the model the request was for
   * @param waiting how many requests were still waiting for that model
   * @param waited how long this one waited
   */
  public NodeBusyException(
      final String node, final String model, final int waiting, final Duration waited) {
    super(
        "Node busy: "
            + node
            + " ("
            + model
            + ") had no free slot after "
            + waited.toSeconds()
            + " s; "
            + waiting
            + " request(s) still waiting");
    this.node = node;
    this.model = model;
    this.waiting = waiting;
  }

  /**
   * The node id.
   *
   * @return e.g. {@code m2max}
   */
  public String node() {
    return node;
  }

  /**
   * The model the request was for.
   *
   * @return the model name
   */
  public String model() {
    return model;
  }

  /**
   * How many requests were still waiting for the model.
   *
   * @return the line's length
   */
  public int waiting() {
    return waiting;
  }
}
