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
package net.blantz.airouter.music;

import java.time.Duration;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Song generation ({@code music.*} in {@code music.properties}): the ACE-Step server, the limits of
 * one request, and the model that leaves its node's memory while a song is made.
 */
@Configuration
@ConfigurationProperties(prefix = "music")
@Getter
@Setter
public class MusicProperties {

  /** Creates the container; Spring binds {@code music.*} into it. */
  public MusicProperties() {}

  /** The ACE-Step server; blank turns {@code /v1/audio/music} off (503). */
  private String url = "";

  /**
   * The port of the program that runs the server ({@code music-server.py}), which gives the models'
   * memory back when asked; blank: it comes back after the server's own idle time only.
   */
  private String controlUrl = "";

  /** The audio format asked for when a request names none: mp3, wav or flac. */
  private String format = "mp3";

  /** Longest lyrics accepted. */
  private int maxLyricsChars = 6000;

  /** Longest style prompt accepted. */
  private int maxPromptChars = 600;

  /** The song's length when a request gives none, in seconds. */
  private int defaultSeconds = 60;

  /** Longest song, in seconds. */
  private int maxSeconds = 300;

  /**
   * Rendering steps asked of the server for each song: 50 for the sft model, 8 for a turbo one; 0
   * leaves it to the server (8).
   */
  private int inferenceSteps;

  /** How long one song may take, model load included. */
  private Duration timeout = Duration.ofMinutes(15);

  /** How long one HTTP call to the server may take. */
  private Duration callTimeout = Duration.ofSeconds(60);

  /** Pause between two looks at a song's job. */
  private Duration pollInterval = Duration.ofSeconds(2);

  /** How long to wait for a server that is restarting to answer {@code /health}. */
  private Duration readyTimeout = Duration.ofMinutes(3);

  /**
   * The backend ({@code backends[n].id}) whose model is unloaded while songs are made, to make room
   * on the node the music server shares with it; blank for none.
   */
  private String swapBackend = "";

  /**
   * How long after the last song the unloaded model is loaded again even though the music server
   * still holds its own models.
   */
  private Duration releaseAfter = Duration.ofMinutes(10);

  /**
   * How long songs may keep the model out while a request waits for it: past it, new songs wait
   * until those requests have run.
   */
  private Duration maxHold = Duration.ofMinutes(15);
}
