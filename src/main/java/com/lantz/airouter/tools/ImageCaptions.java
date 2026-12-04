package com.lantz.airouter.tools;

import java.util.Optional;

/** Describes a generated image in one sentence (the router's vision route implements it). */
public interface ImageCaptions {

  /**
   * Describes the image.
   *
   * @param png the image
   * @return the sentence, or empty when there is none
   */
  Optional<String> caption(byte[] png);
}
