package com.lantz.airouter.music;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lantz.airouter.registry.BackendEntry;
import com.lantz.airouter.registry.BackendHealthMonitor;
import com.lantz.airouter.registry.BackendRegistry;
import com.lantz.airouter.registry.ModelWarmupService;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Makes room for the music server on the node it shares with a chat model. ACE-Step's models take
 * about 23 GB while a song is made, and beside both of the 64 GB Studio's models that pushes the
 * machine into swap, so the model of {@code music.swap-backend} leaves memory for as long as songs
 * are being made (about 3 s to unload, the same to load again):
 *
 * <ul>
 *   <li>{@link #begin} before a song: the first one unloads the model and tells the health monitor
 *       to leave it unloaded;
 *   <li>{@link #end} after it;
 *   <li>{@link #release}, every few seconds: once no song is in flight and the music server has
 *       given its memory back (it restarts itself when idle, see {@code cluster-build/ops/music}),
 *       or {@code music.release-after} has passed since the last song, the model is loaded again.
 * </ul>
 *
 * <p>A request for the unloaded model in between isn't refused: Ollama loads it on demand, and the
 * node swaps until the song is done.
 */
@Component
public class MusicSwap {

  private static final Logger log = LoggerFactory.getLogger(MusicSwap.class);

  private final MusicProperties props;
  private final MusicServer server;
  private final BackendRegistry registry;
  private final BackendHealthMonitor monitor;
  private final ModelWarmupService warmup;
  private final HttpClient http;
  private final Clock clock;
  private final ObjectMapper mapper = new ObjectMapper();

  private final Object lock = new Object();

  /** The backend whose model is out of memory now. */
  private Optional<BackendEntry> held = Optional.empty();

  private int inFlight;
  private Instant lastSong = Instant.EPOCH;

  /**
   * Creates the swap.
   *
   * @param props the {@code music.*} settings
   * @param server the music server
   * @param registry the backends
   * @param monitor warms unloaded models again, unless told to hold
   * @param warmup loads the model again
   */
  @Autowired
  public MusicSwap(
      final MusicProperties props,
      final MusicServer server,
      final BackendRegistry registry,
      final BackendHealthMonitor monitor,
      final ModelWarmupService warmup) {
    this(
        props,
        server,
        registry,
        monitor,
        warmup,
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build(),
        Clock.systemUTC());
  }

  /**
   * Creates the swap with its own HTTP client and clock (tests).
   *
   * @param props the {@code music.*} settings
   * @param server the music server
   * @param registry the backends
   * @param monitor warms unloaded models again, unless told to hold
   * @param warmup loads the model again
   * @param http the client that reaches Ollama
   * @param clock the clock {@code music.release-after} is measured by
   */
  MusicSwap(
      final MusicProperties props,
      final MusicServer server,
      final BackendRegistry registry,
      final BackendHealthMonitor monitor,
      final ModelWarmupService warmup,
      final HttpClient http,
      final Clock clock) {
    this.props = props;
    this.server = server;
    this.registry = registry;
    this.monitor = monitor;
    this.warmup = warmup;
    this.http = http;
    this.clock = clock;
  }

  /** A song is about to be made: the swap model leaves memory, if it hasn't already. */
  public void begin() {
    synchronized (lock) {
      inFlight++;
      if (held.isPresent()) return;
      held = backend();
      if (held.isEmpty()) return;
      final BackendEntry b = held.get();
      monitor.hold(b.url(), b.defaultModel());
      unload(b);
    }
  }

  /** A song is done, made or not. */
  public void end() {
    synchronized (lock) {
      inFlight--;
      lastSong = clock.instant();
    }
  }

  /** Loads the swap model again once the music server has given its memory back. */
  @Scheduled(
      initialDelayString = "${music.release-check-ms:10000}",
      fixedDelayString = "${music.release-check-ms:10000}")
  public void release() {
    synchronized (lock) {
      if (held.isEmpty() || inFlight > 0) return;
      final BackendEntry b = held.get();
      final boolean overdue = !clock.instant().isBefore(lastSong.plus(props.getReleaseAfter()));
      if (!overdue && server.loaded().orElse(false)) return;
      log.info(
          "Music: loading {} on {} again{}",
          b.defaultModel(),
          b.url(),
          overdue ? " (the music server still holds its models)" : "");
      held = Optional.empty();
      monitor.resume(b.url(), b.defaultModel());
      warmup.rewarm(b);
    }
  }

  /**
   * Whether the swap model is out of memory now.
   *
   * @return true between the first {@link #begin} and the {@link #release} that loads it again
   */
  public boolean holding() {
    synchronized (lock) {
      return held.isPresent();
    }
  }

  private Optional<BackendEntry> backend() {
    final String id = props.getSwapBackend();
    if (id.isBlank()) return Optional.empty();
    return registry.allBackends().stream()
        .filter(b -> b.id().equals(id) && !b.defaultModel().isBlank())
        .findFirst();
  }

  /** Ollama unloads a model asked for with {@code keep_alive} 0. */
  private void unload(final BackendEntry b) {
    try {
      final String json =
          mapper.writeValueAsString(
              mapper.createObjectNode().put("model", b.defaultModel()).put("keep_alive", 0));
      final HttpResponse<String> res =
          http.send(
              HttpRequest.newBuilder(URI.create(b.url() + "/api/generate"))
                  .timeout(Duration.ofSeconds(60))
                  .header("Content-Type", "application/json")
                  .POST(HttpRequest.BodyPublishers.ofString(json))
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      if (res.statusCode() == 200) {
        log.info("Music: unloaded {} on {} to make room", b.defaultModel(), b.url());
      } else {
        log.warn("Music: HTTP {} unloading {} on {}", res.statusCode(), b.defaultModel(), b.url());
      }
    } catch (IOException | IllegalArgumentException e) {
      log.warn("Music: couldn't unload {} on {} -- {}", b.defaultModel(), b.url(), e.toString());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
