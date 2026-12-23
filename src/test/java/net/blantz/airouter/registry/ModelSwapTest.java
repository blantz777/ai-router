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
package net.blantz.airouter.registry;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import net.blantz.airouter.gate.NodeBusyException;
import net.blantz.airouter.gate.NodeGate;
import net.blantz.airouter.gate.NodeGates;
import net.blantz.airouter.gate.Priority;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The swap and the node's gate: requests before jobs, and a hold taken up again (Ai-router#41). */
@DisplayName("ModelSwap")
class ModelSwapTest {

  private static final String LOOPBACK = "127.0.0.1";
  private static final Instant START = Instant.parse("2026-12-17T00:00:00Z");

  private final BackendRegistry registry = mock(BackendRegistry.class);
  private final BackendHealthMonitor monitor = mock(BackendHealthMonitor.class);
  private final ModelWarmupService warmup = mock(ModelWarmupService.class);
  private final NodeGates gates = mock(NodeGates.class);
  private final NodeGate.Permit bigOut = mock(NodeGate.Permit.class);
  private final NodeGate.Permit smallOut = mock(NodeGate.Permit.class);
  private final AtomicReference<Instant> now = new AtomicReference<>(START);
  private final AtomicReference<Optional<Boolean>> loaded =
      new AtomicReference<>(Optional.of(true));
  private final AtomicInteger askedToLetGo = new AtomicInteger();
  private final AtomicReference<List<String>> ids =
      new AtomicReference<>(List.of("strong", "fast"));

  private WireMockServer ollama;
  private String url;
  private BackendEntry strong;
  private BackendEntry fast;
  private ModelSwap swap;

  /** A swap over the mocks, whose server answers {@code loaded} when asked what it holds. */
  private ModelSwap swapWith(final java.util.function.Supplier<Optional<Boolean>> serverLoaded) {
    return new ModelSwap(
        new ModelSwap.Settings(
            "Test",
            ids::get,
            List::of,
            () -> Duration.ofMinutes(10),
            () -> Duration.ofMinutes(15),
            serverLoaded,
            askedToLetGo::incrementAndGet),
        registry,
        monitor,
        warmup,
        gates,
        HttpClient.newHttpClient(),
        new Clock() {
          @Override
          public Instant instant() {
            return now.get();
          }

          @Override
          public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
          }

          @Override
          public Clock withZone(final java.time.ZoneId zone) {
            return this;
          }
        });
  }

  @BeforeEach
  void setUp() throws Exception {
    ollama =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    ollama.start();
    url = "http://" + LOOPBACK + ":" + ollama.port();
    ollama.stubFor(post("/api/generate").willReturn(okJson("{\"done\":true}")));
    strong = new BackendEntry("strong", url, BackendType.OLLAMA, "role", "", "s", "big", "60s");
    fast = new BackendEntry("fast", url, BackendType.OLLAMA, "role", "", "f", "small", "60s");
    when(registry.allBackends()).thenReturn(List.of(strong, fast));
    when(gates.reserve(url, "big", Priority.BACKGROUND)).thenReturn(bigOut);
    when(gates.reserve(url, "small", Priority.BACKGROUND)).thenReturn(smallOut);
    when(gates.reserve(url, "big", Priority.INTERACTIVE)).thenReturn(bigOut);
    when(gates.reserve(url, "small", Priority.INTERACTIVE)).thenReturn(smallOut);
    swap = swapWith(loaded::get);
  }

  @AfterEach
  void tearDown() {
    ollama.stop();
  }

  private void verifyUnloaded(final int times, final String model) {
    ollama.verify(
        times,
        postRequestedFor(urlEqualTo("/api/generate"))
            .withRequestBody(matchingJsonPath("$.model", equalTo(model))));
  }

  /** A job that begins on its own thread; the reference holds what it threw, if anything. */
  private Thread job(final AtomicReference<Throwable> thrown) {
    final Thread t =
        new Thread(
            () -> {
              try {
                swap.begin();
              } catch (InterruptedException | RuntimeException e) {
                thrown.set(e);
              }
            });
    t.start();
    return t;
  }

  private static void await(final BooleanSupplier condition) throws InterruptedException {
    final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) throw new AssertionError("timed out");
      Thread.sleep(5);
    }
  }

  private static void assertWaits(final Thread job) throws InterruptedException {
    job.join(300);
    assertTrue(job.isAlive(), "the job waits");
  }

  @Test
  @DisplayName("the first job takes each model out of use at the gate before it unloads it")
  void reservesThenUnloads() throws Exception {
    swap.begin();

    final org.mockito.InOrder order = org.mockito.Mockito.inOrder(gates, monitor);
    order.verify(gates).reserve(url, "big", Priority.BACKGROUND);
    order.verify(monitor).hold(url, "big");
    order.verify(gates).reserve(url, "small", Priority.BACKGROUND);
    order.verify(monitor).hold(url, "small");
    verifyUnloaded(1, "big");
    verifyUnloaded(1, "small");
    assertTrue(swap.holding());

    swap.end();
    loaded.set(Optional.of(false));
    swap.release();
    assertFalse(swap.holding());
    verify(bigOut).close();
    verify(smallOut).close();
    verify(warmup).rewarm(strong);
    verify(warmup).rewarm(fast);
    assertEquals(0, askedToLetGo.get(), "nobody waited for a model");
  }

  @Test
  @DisplayName("a model whose requests aren't done in time: nothing is unloaded, nothing is held")
  void busy() throws Exception {
    final NodeBusyException full = new NodeBusyException("n", "small", 0, Duration.ofMinutes(10));
    when(gates.reserve(url, "small", Priority.BACKGROUND)).thenThrow(full);

    assertSame(full, assertThrows(NodeBusyException.class, swap::begin));

    assertFalse(swap.holding());
    verify(monitor).hold(url, "big");
    verify(monitor).resume(url, "big");
    verify(monitor, never()).hold(url, "small");
    verify(bigOut).close();
    ollama.verify(0, postRequestedFor(urlEqualTo("/api/generate")));
    swap.release();
    verifyNoInteractions(warmup);

    // The next job starts afresh.
    org.mockito.Mockito.doReturn(smallOut).when(gates).reserve(url, "small", Priority.BACKGROUND);
    swap.begin();
    assertTrue(swap.holding());
    verifyUnloaded(1, "big");
  }

  @Test
  @DisplayName("interrupted while it waits for a model's requests: the same, and the next job runs")
  void interrupted() throws Exception {
    when(gates.reserve(url, "big", Priority.BACKGROUND)).thenThrow(new InterruptedException("x"));
    assertThrows(InterruptedException.class, swap::begin);
    assertFalse(swap.holding());
    verify(monitor, never()).hold(anyString(), anyString());
    ollama.verify(0, postRequestedFor(urlEqualTo("/api/generate")));

    org.mockito.Mockito.doReturn(bigOut).when(gates).reserve(url, "big", Priority.BACKGROUND);
    swap.begin();
    assertTrue(swap.holding());
  }

  @Test
  @DisplayName("a job joins a hold while nobody waits for a model, without making room again")
  void joins() throws Exception {
    swap.begin();
    swap.end();
    swap.begin();
    swap.begin();
    verify(gates, times(1)).reserve(url, "big", Priority.BACKGROUND);
    verifyUnloaded(1, "big");
    swap.end();
    loaded.set(Optional.of(false));
    swap.release();
    assertTrue(swap.holding(), "one job is still in flight");
    swap.end();
    swap.release();
    assertFalse(swap.holding());
  }

  @Test
  @DisplayName(
      "a request waits and no job is in flight: the next job waits, the server is asked to let"
          + " go, the models come back, and only then is room made again")
  void requestsBeforeJobs() throws Exception {
    swap.begin();
    swap.end();
    when(gates.queued(url, "small")).thenReturn(1);

    final AtomicReference<Throwable> thrown = new AtomicReference<>();
    final Thread next = job(thrown);
    assertWaits(next);
    verify(gates, times(1)).reserve(url, "big", Priority.BACKGROUND);

    swap.release();
    assertEquals(1, askedToLetGo.get());
    assertTrue(swap.holding(), "the server still holds its model");
    assertWaits(next);

    loaded.set(Optional.of(false));
    swap.release();
    assertEquals(2, askedToLetGo.get());
    verify(bigOut).close();
    verify(smallOut).close();
    next.join(5000);
    assertFalse(next.isAlive());
    assertEquals(null, thrown.get());
    verify(gates, times(2)).reserve(url, "big", Priority.BACKGROUND);
    verifyUnloaded(2, "small");
    assertTrue(swap.holding());
  }

  @Test
  @DisplayName("a request waits while a job is in flight: jobs join until max-hold, then wait")
  void maxHold() throws Exception {
    swap.begin();
    when(gates.queued(url, "big")).thenReturn(2);

    now.set(START.plus(Duration.ofMinutes(15)).minusMillis(1));
    swap.begin();
    verify(gates, times(1)).reserve(url, "big", Priority.BACKGROUND);

    now.set(START.plus(Duration.ofMinutes(15)));
    final AtomicReference<Throwable> thrown = new AtomicReference<>();
    final Thread late = job(thrown);
    assertWaits(late);

    swap.release();
    assertEquals(0, askedToLetGo.get(), "not while a job is in flight");
    swap.end();
    swap.end();
    assertWaits(late);
    loaded.set(Optional.of(false));
    swap.release();
    late.join(5000);
    assertFalse(late.isAlive());
    verify(gates, times(2)).reserve(url, "big", Priority.BACKGROUND);
  }

  @Test
  @DisplayName("a waiting job joins after all when the request that waited gives up")
  void requestGivesUp() throws Exception {
    swap.begin();
    swap.end();
    when(gates.queued(url, "big")).thenReturn(1);
    final AtomicReference<Throwable> thrown = new AtomicReference<>();
    final Thread next = job(thrown);
    assertWaits(next);

    when(gates.queued(url, "big")).thenReturn(0);
    next.join(5000);
    assertFalse(next.isAlive());
    verify(gates, times(1)).reserve(url, "big", Priority.BACKGROUND);

    // And a job that is interrupted while it waits leaves.
    when(gates.queued(url, "big")).thenReturn(1);
    swap.end();
    final Thread other = job(thrown);
    assertWaits(other);
    other.interrupt();
    other.join(5000);
    assertTrue(thrown.get() instanceof InterruptedException, String.valueOf(thrown.get()));
  }

  @Test
  @DisplayName("a second job waits while the first makes room, then joins")
  void waitsForRoomBeingMade() throws Exception {
    final java.util.concurrent.CountDownLatch reserving =
        new java.util.concurrent.CountDownLatch(1);
    final java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
    when(gates.reserve(url, "big", Priority.BACKGROUND))
        .thenAnswer(
            call -> {
              reserving.countDown();
              go.await();
              return bigOut;
            });
    final AtomicReference<Throwable> thrown = new AtomicReference<>();
    final Thread first = job(thrown);
    assertTrue(reserving.await(5, TimeUnit.SECONDS));
    assertFalse(swap.holding(), "room is still being made");
    final Thread second = job(thrown);
    assertWaits(second);
    go.countDown();
    first.join(5000);
    // It is woken as the models go out, not at the next poll a second after it began to wait.
    second.join(450);
    assertFalse(second.isAlive());
    assertEquals(null, thrown.get());
    verify(gates, times(1)).reserve(url, "big", Priority.BACKGROUND);
    swap.end();
    loaded.set(Optional.of(false));
    swap.release();
    assertTrue(swap.holding(), "the second job is in flight");
  }

  @Test
  @DisplayName("a job that waits for the models to come back starts as soon as they have")
  void aWaitingJobIsWokenByTheRelease() throws Exception {
    swap.begin();
    swap.end();
    when(gates.queued(url, "small")).thenReturn(1);
    final AtomicReference<Throwable> thrown = new AtomicReference<>();
    final Thread next = job(thrown);
    await(() -> next.getState() == Thread.State.TIMED_WAITING);

    loaded.set(Optional.of(false));
    swap.release();
    // Woken by the release, not by the next poll, which is a second after it began to wait.
    next.join(600);
    assertFalse(next.isAlive());
    assertEquals(null, thrown.get());
    verify(gates, times(2)).reserve(url, "big", Priority.BACKGROUND);
  }

  @Test
  @DisplayName("a job that begins while the server is asked what it holds keeps the models out")
  void aJobThatBeginsDuringARelease() throws Exception {
    final AtomicBoolean armed = new AtomicBoolean();
    swap =
        swapWith(
            () -> {
              if (armed.compareAndSet(true, false)) {
                try {
                  swap.begin();
                } catch (InterruptedException e) {
                  throw new IllegalStateException(e);
                }
              }
              return Optional.of(false);
            });
    swap.begin();
    swap.end();
    armed.set(true);

    swap.release();

    assertTrue(swap.holding(), "the job that began is in flight");
    verify(warmup, never()).rewarm(strong);
    verify(bigOut, never()).close();
  }

  @Test
  @DisplayName("a release that another release got ahead of leaves the job making room alone")
  void aReleaseThatWasOvertaken() throws Exception {
    final java.util.concurrent.CountDownLatch reserving =
        new java.util.concurrent.CountDownLatch(1);
    final java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
    final AtomicBoolean armed = new AtomicBoolean();
    final AtomicReference<Throwable> thrown = new AtomicReference<>();
    swap =
        swapWith(
            () -> {
              if (armed.compareAndSet(true, false)) {
                // Another release gets there first, and a new job starts making room.
                swap.release();
                job(thrown);
                try {
                  assertTrue(reserving.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                  throw new IllegalStateException(e);
                }
              }
              return Optional.of(false);
            });
    swap.begin();
    swap.end();
    when(gates.reserve(url, "big", Priority.BACKGROUND))
        .thenAnswer(
            call -> {
              reserving.countDown();
              go.await();
              return bigOut;
            });
    armed.set(true);

    swap.release();

    // Room is being made: another job waits for it rather than make it again.
    final Thread other = job(thrown);
    assertWaits(other);
    verify(gates, times(2)).reserve(url, "big", Priority.BACKGROUND);
    go.countDown();
    other.join(5000);
    assertEquals(null, thrown.get());
  }

  @Test
  @DisplayName("the models come back at the release time though the server holds its own")
  void overdue() throws Exception {
    swap.begin();
    now.set(START.plusSeconds(60));
    swap.end();
    now.set(START.plusSeconds(60).plus(Duration.ofMinutes(10)).minusMillis(1));
    swap.release();
    assertTrue(swap.holding());
    now.set(START.plusSeconds(60).plus(Duration.ofMinutes(10)));
    swap.release();
    assertFalse(swap.holding());
    verify(warmup).rewarm(strong);
  }

  @Test
  @DisplayName("at startup a server that holds its models has the hold taken up again")
  void adopts() throws Exception {
    assertTrue(swap.adopt());

    assertTrue(swap.holding());
    verify(gates).reserve(url, "big", Priority.INTERACTIVE);
    verify(monitor).hold(url, "big");
    verify(monitor).hold(url, "small");
    verify(warmup).leaveOut(url, "big");
    verify(warmup).leaveOut(url, "small");
    ollama.verify(0, postRequestedFor(urlEqualTo("/api/generate")));

    // Held as if a job had just ended: released when the server lets go, or at the release time.
    swap.release();
    assertTrue(swap.holding());
    now.set(START.plus(Duration.ofMinutes(10)));
    swap.release();
    assertFalse(swap.holding());
    verify(bigOut).close();
    verify(warmup).rewarm(strong);
    verify(warmup).rewarm(fast);
  }

  @Test
  @DisplayName("a job after a hold was taken up joins it")
  void jobAfterAdopt() throws Exception {
    swap.adopt();
    swap.begin();
    verify(gates, never())
        .reserve(anyString(), anyString(), org.mockito.ArgumentMatchers.eq(Priority.BACKGROUND));
    swap.end();
    loaded.set(Optional.of(false));
    swap.release();
    assertFalse(swap.holding());
  }

  @Test
  @DisplayName("nothing is taken up when the server holds nothing, is down, or has no backends")
  void nothingToAdopt() throws Exception {
    loaded.set(Optional.of(false));
    assertFalse(swap.adopt());
    loaded.set(Optional.empty());
    assertFalse(swap.adopt());
    loaded.set(Optional.of(true));
    ids.set(List.of());
    assertFalse(swap.adopt());
    assertFalse(swap.holding());
    verifyNoInteractions(monitor, warmup, gates);
  }

  @Test
  @DisplayName("a hold that can't be taken up at the gate is left alone; an interrupt is kept")
  void adoptFails() throws Exception {
    when(gates.reserve(any(), any(), any()))
        .thenThrow(new NodeBusyException("n", "big", 1, Duration.ZERO));
    assertFalse(swap.adopt());
    assertFalse(swap.holding());
    verify(monitor, never()).hold(anyString(), anyString());

    org.mockito.Mockito.doThrow(new InterruptedException("x"))
        .when(gates)
        .reserve(any(), any(), any());
    assertFalse(swap.adopt());
    assertTrue(Thread.interrupted());
  }
}
