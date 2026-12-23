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
package net.blantz.airouter.speech;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.Getter;
import lombok.Setter;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Text to speech ({@code tts.*} in {@code tts.properties}, cluster-build#19): the mlx-audio server,
 * its model, and the voices, each a reference clip and its transcript.
 */
@Configuration
@ConfigurationProperties(prefix = "tts")
@Getter
@Setter
public class SpeechProperties {

  /** Creates the container; Spring binds {@code tts.*} into it. */
  public SpeechProperties() {}

  /** The mlx-audio server; blank turns {@code /v1/audio/speech} off (503). */
  private String url = "";

  /** The model that speaks in a reference clip's voice (Qwen3-TTS Base). */
  private String model = "";

  /** The voice used when a request names none, or one not configured (OpenAI's "alloy", say). */
  private String defaultVoice = "spock";

  /** Longest input accepted; Spock sends an answer a few sentences at a time. */
  private int maxInputChars = 1500;

  /** How long one request may take. */
  private Duration timeout = Duration.ofSeconds(120);

  /** Voices by name. */
  private Map<String, Voice> voices = new LinkedHashMap<>();

  /** One voice: a clip on the TTS server's host and what it says. */
  @Getter
  @Setter
  public static class Voice {

    /** Creates an empty voice; Spring binds {@code tts.voices.<name>.*} into it. */
    public Voice() {}

    /** Path of the reference clip (WAV), read by the TTS server. */
    private @Nullable String refAudio;

    /** The clip's transcript. */
    private @Nullable String refText;
  }
}
