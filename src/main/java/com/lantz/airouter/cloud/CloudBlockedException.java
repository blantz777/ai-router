package com.lantz.airouter.cloud;

import com.lantz.cloudchat.CloudChatException;

/** A cloud call refused before it was sent: cloud calls are off, or today's budget is spent. */
public class CloudBlockedException extends CloudChatException {

  private static final long serialVersionUID = 1L;

  /**
   * Creates the exception.
   *
   * @param message why the call was refused
   */
  public CloudBlockedException(final String message) {
    super(message, null);
  }
}
