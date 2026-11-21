package com.lantz.airouter.gate;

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
