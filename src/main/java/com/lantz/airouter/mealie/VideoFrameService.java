package com.lantz.airouter.mealie;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Reads what a recipe video shows rather than says: samples frames with {@code ffmpeg} and asks the
 * cluster's vision model to transcribe on-screen text and visible ingredients.
 *
 * <p>Many recipe reels are music-only, with the whole recipe in text overlays ("half an onion",
 * "cook on high 4 hours"), so the transcript alone is often empty.
 */
@Service
public class VideoFrameService {

  private static final Logger log = LoggerFactory.getLogger(VideoFrameService.class);

  private static final Pattern DURATION =
      Pattern.compile("Duration: (\\d+):(\\d{2}):(\\d{2}(?:\\.\\d+)?)");

  static final String OCR_PROMPT =
      "These are frames, in order, from a short recipe video. Transcribe every piece of on-screen"
          + " text overlay exactly as written, in order, without repeating text that stays on"
          + " screen across frames. Then list any ingredients or steps that are clearly shown but"
          + " not written. Plain text only.";

  private final MealieProperties props;
  private final ObjectMapper objectMapper;
  private final HttpClient http;

  /**
   * Creates the service with the ffmpeg and vision-model properties.
   *
   * @param props ffmpeg path, frame limits and vision endpoint, bound from {@code mealie.*}
   * @param objectMapper shared Jackson mapper
   */
  public VideoFrameService(MealieProperties props, ObjectMapper objectMapper) {
    this.props = props;
    this.objectMapper = objectMapper;
    this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
  }

  /**
   * Describes the on-screen text and visible ingredients of a video.
   *
   * <p>Best-effort: the transcript and caption can still produce a recipe on their own, so any
   * failure (ffmpeg missing, an audio-only file, the vision model down) is logged and yields an
   * empty string instead of failing the import.
   *
   * @param video the raw video bytes
   * @param filename the original filename, whose extension helps ffmpeg detect the container
   * @return the vision model's notes, one section per frame batch, or an empty string
   */
  public String describe(byte[] video, String filename) {
    try {
      List<byte[]> frames = extractFrames(video, filename);
      return frames.isEmpty() ? "" : readFrames(frames);
    } catch (Exception e) {
      log.warn("VideoFrameService.describe: skipping on-screen text — {}", e.getMessage());
      return "";
    }
  }

  /**
   * Samples up to {@code mealie.max-frames} JPEG frames, evenly across the video (at most one per
   * second), scaled to 512px wide.
   *
   * @param video the raw video bytes
   * @param filename the original filename
   * @return the frames in order; empty for audio-only input
   * @throws Exception if ffmpeg cannot be run or times out
   */
  List<byte[]> extractFrames(byte[] video, String filename) throws Exception {
    Path dir = Files.createTempDirectory("mealie-frames-");
    try {
      Path input = dir.resolve("input" + extension(filename));
      Files.write(input, video);

      double seconds = probeDurationSeconds(input, dir);
      int maxFrames = props.getMaxFrames();
      double fps = seconds > 0 ? Math.min(1.0, maxFrames / seconds) : 1.0;

      runFfmpeg(
          dir,
          List.of(
              "-y",
              "-i",
              input.toString(),
              "-vf",
              String.format(Locale.ROOT, "fps=%.4f,scale=512:-2", fps),
              "-frames:v",
              String.valueOf(maxFrames),
              "-q:v",
              "4",
              dir.resolve("frame%03d.jpg").toString()));

      List<byte[]> frames = new ArrayList<>();
      try (Stream<Path> files = Files.list(dir)) {
        for (Path p :
            files.filter(p -> p.getFileName().toString().startsWith("frame")).sorted().toList()) {
          frames.add(Files.readAllBytes(p));
        }
      }
      return frames;
    } finally {
      deleteRecursively(dir);
    }
  }

  /** {@code ffmpeg -i} with no output prints the container duration and exits non-zero. */
  private double probeDurationSeconds(Path input, Path dir) throws Exception {
    String out = runFfmpeg(dir, List.of("-i", input.toString()));
    return parseDurationSeconds(out);
  }

  static double parseDurationSeconds(String ffmpegOutput) {
    Matcher m = DURATION.matcher(ffmpegOutput);
    if (!m.find()) {
      return 0;
    }
    return Integer.parseInt(m.group(1)) * 3600
        + Integer.parseInt(m.group(2)) * 60
        + Double.parseDouble(m.group(3));
  }

  private String runFfmpeg(Path dir, List<String> args) throws Exception {
    Path log = Files.createTempFile(dir, "ffmpeg", ".log");
    List<String> command = new ArrayList<>();
    command.add(props.getFfmpegPath());
    command.add("-hide_banner");
    command.addAll(args);
    Process process =
        new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
    if (!process.waitFor(props.getFfmpegTimeoutSeconds(), TimeUnit.SECONDS)) {
      process.destroyForcibly();
      throw new RuntimeException("ffmpeg timed out");
    }
    return Files.readString(log, StandardCharsets.UTF_8);
  }

  /**
   * Sends frames to the vision model in batches of {@code mealie.frames-per-batch}; one call with
   * dozens of images made the model skip overlays and garble text in testing.
   */
  String readFrames(List<byte[]> frames) throws Exception {
    int batchSize = Math.max(1, props.getFramesPerBatch());
    StringBuilder notes = new StringBuilder();
    for (int start = 0; start < frames.size(); start += batchSize) {
      int end = Math.min(frames.size(), start + batchSize);
      String text = readBatch(frames.subList(start, end));
      if (!text.isBlank()) {
        if (!notes.isEmpty()) {
          notes.append("\n\n");
        }
        notes.append("Frames ").append(start + 1).append('-').append(end).append(":\n");
        notes.append(text.strip());
      }
    }
    return notes.toString();
  }

  private String readBatch(List<byte[]> frames) throws Exception {
    List<Object> content = new ArrayList<>();
    content.add(Map.of("type", "text", "text", OCR_PROMPT));
    for (byte[] frame : frames) {
      String dataUrl = "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(frame);
      content.add(Map.of("type", "image_url", "image_url", Map.of("url", dataUrl)));
    }
    String body =
        objectMapper.writeValueAsString(
            Map.of(
                "model", props.getVisionModel(),
                "max_tokens", 1500,
                "messages", List.of(Map.of("role", "user", "content", content))));

    HttpRequest request =
        HttpRequest.newBuilder()
            .uri(URI.create(props.getVisionUrl()))
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(props.getVisionTimeoutSeconds()))
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
    HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() != 200) {
      String excerpt = response.body().substring(0, Math.min(300, response.body().length()));
      throw new RuntimeException("Vision API error (" + response.statusCode() + "): " + excerpt);
    }
    JsonNode json = objectMapper.readTree(response.body());
    return json.path("choices").path(0).path("message").path("content").asText("");
  }

  private static String extension(String filename) {
    if (filename == null) {
      return "";
    }
    int dot = filename.lastIndexOf('.');
    String ext = dot >= 0 ? filename.substring(dot) : "";
    return ext.matches("\\.[A-Za-z0-9]{1,5}") ? ext : "";
  }

  private static void deleteRecursively(Path dir) {
    try (Stream<Path> paths = Files.walk(dir)) {
      paths.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    } catch (IOException ignored) {
      // Best-effort cleanup of a temp directory.
    }
  }
}
