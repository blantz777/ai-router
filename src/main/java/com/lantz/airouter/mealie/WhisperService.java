package com.lantz.airouter.mealie;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpClient.Version;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Transcribes audio/video files via a self-hosted OpenAI-Whisper ASR webservice. */
@Service
public class WhisperService {

  private final HttpClient http;
  private final MealieProperties props;

  /**
   * Creates the service with the Whisper connection properties.
   *
   * @param props Whisper base URL, bound from {@code mealie.*} properties
   */
  public WhisperService(MealieProperties props) {
    this.props = props;
    this.http =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .version(Version.HTTP_1_1)
            .build();
  }

  /**
   * Transcribes an audio/video file by uploading it to the Whisper ASR webservice.
   *
   * @param fileBytes the raw file content
   * @param filename original filename, used to set the multipart form field
   * @return the transcript text
   * @throws Exception if the HTTP call fails or Whisper returns a non-2xx status
   */
  public String transcribe(byte[] fileBytes, String filename) throws Exception {
    String boundary = "WhisperBoundary" + UUID.randomUUID().toString().replace("-", "");
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    byte[] crlf = "\r\n".getBytes(StandardCharsets.UTF_8);

    baos.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
    baos.write(
        ("Content-Disposition: form-data; name=\"audio_file\"; filename=\"" + filename + "\"\r\n")
            .getBytes(StandardCharsets.UTF_8));
    baos.write("Content-Type: application/octet-stream\r\n".getBytes(StandardCharsets.UTF_8));
    baos.write(crlf);
    baos.write(fileBytes);
    baos.write(crlf);
    baos.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

    HttpRequest request =
        HttpRequest.newBuilder()
            .uri(
                URI.create(
                    props.getWhisperBaseUrl()
                        // vad_filter: skip non-speech audio; on music-only reels Whisper otherwise
                        // hallucinates lyrics (e.g. a Russian singer's name on a cooking video).
                        + "/asr?task=transcribe&encode=true&output=txt&vad_filter=true"))
            .header("Content-Type", "multipart/form-data; boundary=" + boundary)
            .timeout(Duration.ofMinutes(10))
            .POST(HttpRequest.BodyPublishers.ofByteArray(baos.toByteArray()))
            .build();

    HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() >= 300) {
      throw new RuntimeException(
          "Whisper API error (" + response.statusCode() + "): " + response.body());
    }
    return response.body().strip();
  }
}
