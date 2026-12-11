package com.lantz.airouter.art;

import java.time.Duration;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Picture generation ({@code art.*} in {@code art.properties}): the art server, the limits of one
 * request, and the size of a slide or a cover when a request gives none.
 */
@Configuration
@ConfigurationProperties(prefix = "art")
@Getter
@Setter
public class ArtProperties {

  /** Creates the container; Spring binds {@code art.*} into it. */
  public ArtProperties() {}

  /** The art server; blank turns {@code /v1/images/art} off (503). */
  private String url = "";

  /** Longest prompt accepted. */
  private int maxPromptChars = 2000;

  /** How long one picture may take, queueing and model load included. */
  private Duration timeout = Duration.ofMinutes(15);

  /** A slide's width when a request gives none, in pixels. */
  private int slideWidth = 1280;

  /** A slide's height when a request gives none, in pixels. */
  private int slideHeight = 720;

  /** A cover's width when a request gives none, in pixels. */
  private int coverWidth = 1024;

  /** A cover's height when a request gives none, in pixels. */
  private int coverHeight = 1024;
}
