package com.lantz.airouter.music;

/** The music server didn't make the song; the message is a short reason for logs and metrics. */
class MusicException extends Exception {

  private static final long serialVersionUID = 1L;

  private final String reason;

  /**
   * Creates the exception.
   *
   * @param reason a short reason, such as {@code failed} or {@code timeout}
   */
  MusicException(final String reason) {
    super(reason);
    this.reason = reason;
  }

  /**
   * Why there is no song.
   *
   * @return the short reason
   */
  String reason() {
    return reason;
  }
}
