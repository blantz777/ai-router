package com.lantz.airouter.registry;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Makes room on a node for a model server that shares it with Ollama's models (the music server and
 * the art server on the 64 GB Studio). The models named leave memory for as long as the server is
 * at work:
 *
 * <ul>
 *   <li>{@link #begin} before a job: the first one unloads the models and tells the health monitor
 *       to leave the backends' models unloaded;
 *   <li>{@link #end} after it;
 *   <li>{@link #release}, every few seconds: once no job is in flight and the server has given its
 *       memory back, or the release time has passed since the last job, the backends' models are
 *       loaded again. The other models ({@link Settings#others}) come back when someone asks for
 *       them.
 * </ul>
 *
 * <p>A request for an unloaded model in between isn't refused: Ollama loads it on demand, and the
 * node swaps until the job is done.
 */
public final class ModelSwap {

  private static final Logger log = LoggerFactory.getLogger(ModelSwap.class);

  /**
   * A model on an Ollama server.
   *
   * @param url the Ollama server
   * @param model the model's name
   */
  public record Target(String url, String model) {}

  /**
   * What one swap does; each part is read again whenever it is needed, so settings may change.
   *
   * @param what the server made room for, as the log names it ({@code Music}, {@code Art})
   * @param backends ids of the backends whose default model is unloaded, and loaded again after
   * @param others models that are only unloaded
   * @param releaseAfter how long after the last job the models come back at the latest
   * @param loaded whether the server holds its models now; empty when it doesn't answer
   */
  public record Settings(
      String what,
      Supplier<List<String>> backends,
      Supplier<List<Target>> others,
      Supplier<Duration> releaseAfter,
      Supplier<Optional<Boolean>> loaded) {}

  private final Settings settings;
  private final BackendRegistry registry;
  private final BackendHealthMonitor monitor;
  private final ModelWarmupService warmup;
  private final HttpClient http;
  private final Clock clock;
  private final ObjectMapper mapper = new ObjectMapper();

  private final Object lock = new Object();

  /** Whether models are out of memory now. */
  private boolean active;

  /** The backends whose models are out of memory now. */
  private List<BackendEntry> held = List.of();

  private int inFlight;
  private Instant lastJob = Instant.EPOCH;

  /**
   * Creates the swap.
   *
   * @param settings what to unload, and when to load it again
   * @param registry the backends
   * @param monitor warms unloaded models again, unless told to hold
   * @param warmup loads a model again
   * @param http the client that reaches Ollama
   * @param clock the clock the release time is measured by
   */
  public ModelSwap(
      final Settings settings,
      final BackendRegistry registry,
      final BackendHealthMonitor monitor,
      final ModelWarmupService warmup,
      final HttpClient http,
      final Clock clock) {
    this.settings = settings;
    this.registry = registry;
    this.monitor = monitor;
    this.warmup = warmup;
    this.http = http;
    this.clock = clock;
  }

  /**
   * The HTTP client a swap reaches Ollama with.
   *
   * @return a new client
   */
  public static HttpClient client() {
    return HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(5))
        .build();
  }

  /** A job is about to start: the models leave memory, if they haven't already. */
  public void begin() {
    synchronized (lock) {
      inFlight++;
      if (active) return;
      final List<BackendEntry> backends = backends();
      final List<Target> others = settings.others().get();
      if (backends.isEmpty() && others.isEmpty()) return;
      active = true;
      held = backends;
      for (final BackendEntry b : backends) {
        monitor.hold(b.url(), b.defaultModel());
        unload(b.url(), b.defaultModel());
      }
      for (final Target t : others) unload(t.url(), t.model());
    }
  }

  /** A job is done, well or not. */
  public void end() {
    synchronized (lock) {
      inFlight--;
      lastJob = clock.instant();
    }
  }

  /** Loads the backends' models again once the server has given its memory back. */
  public void release() {
    synchronized (lock) {
      if (!active || inFlight > 0) return;
      final boolean overdue =
          !clock.instant().isBefore(lastJob.plus(settings.releaseAfter().get()));
      if (!overdue && settings.loaded().get().orElse(false)) return;
      for (final BackendEntry b : held) {
        log.info(
            "{}: done with {} on {} (server past its release time: {})",
            settings.what(),
            b.defaultModel(),
            b.url(),
            overdue);
        monitor.resume(b.url(), b.defaultModel());
        // Another swap may still need the model out (a song and a picture share a machine).
        if (monitor.held(b.url(), b.defaultModel())) continue;
        warmup.rewarm(b);
      }
      held = List.of();
      active = false;
    }
  }

  /**
   * Whether models are out of memory now.
   *
   * @return true between the first {@link #begin} and the {@link #release} that ends it
   */
  public boolean holding() {
    synchronized (lock) {
      return active;
    }
  }

  private List<BackendEntry> backends() {
    final List<String> ids = settings.backends().get();
    return registry.allBackends().stream()
        .filter(b -> ids.contains(b.id()) && !b.defaultModel().isBlank())
        .toList();
  }

  /** Ollama unloads a model asked for with {@code keep_alive} 0. */
  private void unload(final String url, final String model) {
    try {
      final String json =
          mapper.writeValueAsString(
              mapper.createObjectNode().put("model", model).put("keep_alive", 0));
      final HttpResponse<String> res =
          http.send(
              HttpRequest.newBuilder(URI.create(url + "/api/generate"))
                  .timeout(Duration.ofSeconds(60))
                  .header("Content-Type", "application/json")
                  .POST(HttpRequest.BodyPublishers.ofString(json))
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      log.info(
          "{}: asked {} to unload {} to make room: HTTP {}",
          settings.what(),
          url,
          model,
          res.statusCode());
    } catch (IOException | IllegalArgumentException e) {
      log.warn("{}: couldn't unload {} on {} -- {}", settings.what(), model, url, e.toString());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
