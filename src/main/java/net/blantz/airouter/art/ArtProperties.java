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
package net.blantz.airouter.art;

import java.time.Duration;
import java.util.List;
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

  /** A poster's size when the request gives none: a portrait sheet. */
  private int posterWidth = 832;

  private int posterHeight = 1216;

  /** The longest photo a poster request may carry, in base64 characters (about 12 MB of file). */
  private int maxImageChars = 16_000_000;

  /** Ids of the backends whose model leaves memory while pictures are painted; none: nothing. */
  private List<String> swapBackends = List.of();

  /** An Ollama server with one more model to unload meanwhile (the image model); blank: none. */
  private String unloadUrl = "";

  /** That model's name; blank: none. */
  private String unloadModel = "";

  /** How long after the last picture the backends' models are loaded again at the latest. */
  private Duration releaseAfter = Duration.ofMinutes(10);

  /**
   * How long pictures may keep the backends' models out while a request waits for one of them: past
   * it, new pictures wait until those requests have run.
   */
  private Duration maxHold = Duration.ofMinutes(15);
}
