package com.lantz.airouter.mealie;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("RecipeJobService")
class RecipeJobServiceTest {

  private static final Instant T0 = Instant.parse("2026-10-25T12:00:00Z");

  /** Clock whose time the test can move forward. */
  private static final class MutableClock extends Clock {
    private Instant now = T0;

    @Override
    public ZoneOffset getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  @Test
  @DisplayName("successful job reports DONE with its result")
  void jobDone() {
    RecipeJobService service = new RecipeJobService(new DirectExecutorService(), Clock.systemUTC());
    String id = service.submit(() -> Map.of("name", "Bread"));

    RecipeJobService.Job job = service.get(id).orElseThrow();
    assertEquals(RecipeJobService.Status.DONE, job.status());
    assertEquals(Map.of("name", "Bread"), job.recipe());
    assertNotNull(job.finishedAt());
  }

  @Test
  @DisplayName("failing job reports ERROR with a plain message and the technical detail")
  void jobError() {
    RecipeJobService service = new RecipeJobService(new DirectExecutorService(), Clock.systemUTC());
    String id =
        service.submit(
            () -> {
              throw new IllegalStateException("Whisper down");
            });

    RecipeJobService.Job job = service.get(id).orElseThrow();
    assertEquals(RecipeJobService.Status.ERROR, job.status());
    assertEquals(RecipeJobService.FALLBACK_ERROR, job.error());
    assertEquals("Whisper down", job.detail());
  }

  @Test
  @DisplayName("exception without a message falls back to its toString")
  void jobErrorNoMessage() {
    RecipeJobService service = new RecipeJobService(new DirectExecutorService(), Clock.systemUTC());
    String id =
        service.submit(
            () -> {
              throw new IllegalStateException();
            });

    assertEquals("java.lang.IllegalStateException", service.get(id).orElseThrow().detail());
  }

  @Test
  @DisplayName("job reports RUNNING until its work finishes")
  void jobRunning() throws Exception {
    RecipeJobService service = new RecipeJobService();
    CountDownLatch release = new CountDownLatch(1);
    String id =
        service.submit(
            () -> {
              release.await();
              return "ok";
            });

    assertEquals(RecipeJobService.Status.RUNNING, service.get(id).orElseThrow().status());
    release.countDown();
    for (int i = 0;
        i < 200 && service.get(id).orElseThrow().status() != RecipeJobService.Status.DONE;
        i++) {
      Thread.sleep(10);
    }
    assertEquals(RecipeJobService.Status.DONE, service.get(id).orElseThrow().status());
    service.shutdown();
  }

  @Test
  @DisplayName("unknown id is empty")
  void unknownJob() {
    assertTrue(new RecipeJobService().get("nope").isEmpty());
  }

  @Test
  @DisplayName("finished jobs are evicted after the retention period, running jobs are kept")
  void eviction() {
    MutableClock clock = new MutableClock();
    boolean[] hold = {false};
    RecipeJobService service =
        new RecipeJobService(
            new DirectExecutorService() {
              @Override
              public void execute(Runnable command) {
                if (!hold[0]) {
                  command.run(); // held-back jobs never run, so they stay RUNNING
                }
              }
            },
            clock);
    String finished = service.submit(() -> "old");
    hold[0] = true;
    String running = service.submit(() -> "never runs");

    clock.now = T0.plus(RecipeJobService.RETENTION).plus(Duration.ofSeconds(1));
    service.submit(() -> "new");

    assertTrue(service.get(finished).isEmpty());
    assertTrue(service.get(running).isPresent());
  }
}
