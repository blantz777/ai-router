package com.lantz.airouter.mealie;

import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Runs long recipe imports (video download + transcription + generation) in the background, so the
 * browser polls for the result instead of holding one HTTP request open for several minutes — long
 * enough for browsers to give up on it.
 */
@Service
public class RecipeJobService {

  /** How long a finished job's result stays available for the browser to collect. */
  static final Duration RETENTION = Duration.ofHours(1);

  /** Lifecycle state of a background job. */
  public enum Status {
    /** Still working. */
    RUNNING,
    /** Finished; {@link Job#recipe()} holds the result. */
    DONE,
    /** Failed; {@link Job#error()} holds the message. */
    ERROR
  }

  /**
   * Snapshot of a background job.
   *
   * @param status current state
   * @param recipe the generated recipe once {@link Status#DONE}, otherwise {@code null}
   * @param error a plain-language failure message once {@link Status#ERROR}, otherwise {@code null}
   * @param detail the technical failure message once {@link Status#ERROR}, otherwise {@code null}
   * @param finishedAt when the job finished, or {@code null} while running
   */
  public record Job(
      Status status, Object recipe, String error, String detail, Instant finishedAt) {}

  /** Shown when a job fails for a reason {@link FriendlyErrors} has no specific wording for. */
  static final String FALLBACK_ERROR =
      "We couldn't get a recipe from this video. Please try again, or try a different video.";

  private static final Logger log = LoggerFactory.getLogger(RecipeJobService.class);

  private final Map<String, Job> jobs = new ConcurrentHashMap<>();
  private final ExecutorService executor;
  private final Clock clock;

  /** Creates the service with a virtual-thread executor and the system clock. */
  public RecipeJobService() {
    this(Executors.newVirtualThreadPerTaskExecutor(), Clock.systemUTC());
  }

  RecipeJobService(ExecutorService executor, Clock clock) {
    this.executor = executor;
    this.clock = clock;
  }

  /**
   * Starts {@code work} in the background.
   *
   * @param work produces the recipe object; any exception it throws becomes the job's error
   * @return the id to poll with {@link #get(String)}
   */
  public String submit(Callable<Object> work) {
    evictExpired();
    String id = UUID.randomUUID().toString();
    jobs.put(id, new Job(Status.RUNNING, null, null, null, null));
    executor.execute(
        () -> {
          try {
            jobs.put(id, new Job(Status.DONE, work.call(), null, null, clock.instant()));
          } catch (Exception e) {
            String detail = FriendlyErrors.detail(e);
            log.warn("RecipeJobService: job {} failed: {}", id, detail);
            jobs.put(
                id,
                new Job(
                    Status.ERROR,
                    null,
                    FriendlyErrors.explain(e, FALLBACK_ERROR),
                    detail,
                    clock.instant()));
          }
        });
    return id;
  }

  /**
   * Looks up a job.
   *
   * @param id the id returned by {@link #submit(Callable)}
   * @return the job's current snapshot, or empty if unknown or already evicted
   */
  public Optional<Job> get(String id) {
    return Optional.ofNullable(jobs.get(id));
  }

  private void evictExpired() {
    Instant cutoff = clock.instant().minus(RETENTION);
    jobs.values().removeIf(j -> j.finishedAt() != null && j.finishedAt().isBefore(cutoff));
  }

  /** Stops accepting work and interrupts running jobs on shutdown. */
  @PreDestroy
  public void shutdown() {
    executor.shutdownNow();
  }
}
