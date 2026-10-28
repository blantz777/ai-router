package com.lantz.airouter.mealie;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;

/**
 * Downloads recipe videos from social-media links (Facebook, Instagram, TikTok, YouTube, ...) via
 * the {@code yt-dlp} command-line tool, so they can be transcribed without a local file.
 */
@Service
public class VideoDownloadService {

  /** Base name yt-dlp writes the media and its {@code .info.json} sidecar under. */
  private static final String MEDIA_BASENAME = "media";

  private final MealieProperties props;
  private final ObjectMapper objectMapper;

  /**
   * A downloaded video/audio file plus the post metadata yt-dlp extracted alongside it.
   *
   * @param bytes the raw media content
   * @param filename the media filename (e.g. {@code media.mp4}), passed on to Whisper and ffmpeg
   * @param title the post/video title, or an empty string if unavailable
   * @param description the post caption/description, or an empty string if unavailable
   */
  public record DownloadedMedia(byte[] bytes, String filename, String title, String description) {}

  /**
   * Creates the service with the yt-dlp location and timeout properties.
   *
   * @param props yt-dlp path and timeout, bound from {@code mealie.*} properties
   * @param objectMapper shared Jackson mapper used to read yt-dlp's info JSON
   */
  public VideoDownloadService(MealieProperties props, ObjectMapper objectMapper) {
    this.props = props;
    this.objectMapper = objectMapper;
  }

  /**
   * Downloads the video (at most 720p) behind a post URL.
   *
   * @param url an http(s) link to a video post
   * @return the downloaded media and its title/caption
   * @throws IllegalArgumentException if {@code url} is not an http(s) URL
   * @throws Exception if yt-dlp fails, times out, or produces no media file
   */
  public DownloadedMedia download(String url) throws Exception {
    validateUrl(url);
    Path dir = Files.createTempDirectory("mealie-video-");
    try {
      Path log = dir.resolve("yt-dlp.log");
      List<String> command = new ArrayList<>();
      command.add(props.getYtDlpPath());
      command.addAll(
          List.of(
              "--no-playlist",
              "--no-progress",
              "--write-info-json",
              // Video, not just audio: many reels show the recipe only as on-screen text.
              // Prefer one pre-muxed file; 720p is plenty for reading overlays.
              "-f",
              "b[height<=?720]/bv*[height<=?720]+ba/b",
              "--merge-output-format",
              "mp4",
              "--ffmpeg-location",
              props.getFfmpegPath(),
              "--max-filesize",
              "500M",
              "-o",
              dir.resolve(MEDIA_BASENAME + ".%(ext)s").toString(),
              "--",
              url));

      Process process =
          new ProcessBuilder(command)
              .redirectErrorStream(true)
              .redirectOutput(log.toFile())
              .start();
      if (!process.waitFor(props.getYtDlpTimeoutSeconds(), TimeUnit.SECONDS)) {
        process.destroyForcibly();
        throw new RuntimeException(
            "yt-dlp timed out after " + props.getYtDlpTimeoutSeconds() + "s downloading " + url);
      }
      if (process.exitValue() != 0) {
        throw new RuntimeException(
            "yt-dlp failed (exit " + process.exitValue() + "): " + tail(log));
      }

      Path media =
          findMediaFile(dir)
              .orElseThrow(
                  () -> new RuntimeException("yt-dlp produced no media file: " + tail(log)));
      JsonNode info = readInfo(dir.resolve(MEDIA_BASENAME + ".info.json"));
      return new DownloadedMedia(
          Files.readAllBytes(media),
          media.getFileName().toString(),
          info.path("title").asText(""),
          info.path("description").asText(""));
    } finally {
      deleteRecursively(dir);
    }
  }

  static void validateUrl(String url) {
    URI uri;
    try {
      uri = new URI(url);
    } catch (URISyntaxException e) {
      throw new IllegalArgumentException("Invalid URL: " + url, e);
    }
    String scheme = uri.getScheme();
    if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
        || uri.getHost() == null) {
      throw new IllegalArgumentException("URL must be an http(s) link: " + url);
    }
  }

  private static Optional<Path> findMediaFile(Path dir) throws IOException {
    try (Stream<Path> files = Files.list(dir)) {
      return files
          .filter(
              p -> {
                String name = p.getFileName().toString();
                return name.startsWith(MEDIA_BASENAME + ".")
                    && !name.endsWith(".info.json")
                    && !name.endsWith(".part");
              })
          .findFirst();
    }
  }

  private JsonNode readInfo(Path infoJson) {
    try {
      return objectMapper.readTree(infoJson.toFile());
    } catch (IOException e) {
      // Metadata is a nice-to-have; the transcript alone is still usable.
      return objectMapper.createObjectNode();
    }
  }

  /** Last ~1 KB of yt-dlp output, enough to show the actual error line. */
  private static String tail(Path log) {
    try {
      String out = Files.readString(log, StandardCharsets.UTF_8).strip();
      return out.length() > 1000 ? out.substring(out.length() - 1000) : out;
    } catch (IOException e) {
      return "(no output)";
    }
  }

  private static void deleteRecursively(Path dir) {
    try (Stream<Path> paths = Files.walk(dir)) {
      paths.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    } catch (IOException ignored) {
      // Best-effort cleanup of a temp directory.
    }
  }
}
