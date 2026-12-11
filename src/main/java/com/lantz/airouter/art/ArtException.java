package com.lantz.airouter.art;

/** The art server didn't make the picture; the message is a short reason for logs and metrics. */
class ArtException extends Exception {

  private static final long serialVersionUID = 1L;

  private final String reason;

  /**
   * Creates the exception.
   *
   * @param reason a short reason, such as {@code http_500} or {@code no_image}
   */
  ArtException(final String reason) {
    super(reason);
    this.reason = reason;
  }

  /**
   * Why there is no picture.
   *
   * @return the short reason
   */
  String reason() {
    return reason;
  }
}
