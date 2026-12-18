package com.lantz.airouter.music;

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
