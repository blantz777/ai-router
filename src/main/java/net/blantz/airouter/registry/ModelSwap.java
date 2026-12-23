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

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import net.blantz.airouter.gate.NodeBusyException;
import net.blantz.airouter.gate.NodeGate;
import net.blantz.airouter.gate.NodeGates;
import net.blantz.airouter.gate.Priority;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Makes room on a node for a model server that shares it with Ollama's models (the music server and
 * the art server on the 64 GB Studio). The models named leave memory for as long as the server is
 * at work:
 *
 * <ul>
 *   <li>{@link #begin} before a job: the first one takes the backends' models out of use at the
 *       node's gate, once their requests in flight are done, unloads them and tells the health
 *       monitor to leave them unloaded;
 *   <li>{@link #end} after it;
 *   <li>{@link #release}, every few seconds: once no job is in flight and the server has given its
 *       memory back, or the release time has passed since the last job, the backends' models are
 *       back in use and loaded again. The other models ({@link Settings#others}) come back when
 *       someone asks for them.
 * </ul>
 *
 * <p>A request for one of the backends' models in between waits in the gate's line, and gives up
 * there like any request that waits too long (Ai-router#41; it used to load the model beside the
 * server's, and the node swapped). Requests come before jobs:
 *
 * <ul>
 *   <li>a job waits for room behind the requests already in line (the reservation is made at {@link
 *       Priority#BACKGROUND});
 *   <li>while a request waits, no new job joins a hold that has no job in flight, or one that has
 *       lasted {@link Settings#maxHold}: it waits until the models have been back in use. So the
 *       jobs in flight finish, the server is asked to give its memory back ({@link
 *       Settings#letGo}), the waiting requests run, and then the next job makes room again.
 * </ul>
 *
 * <p>The hold is in memory only. A router that starts while the server still holds its models (it
 * was restarted during a job, which goes on without it) {@linkplain #adopt takes the hold up
 * again}, so the startup warmup doesn't load the chat models beside a server at work.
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
   * @param maxHold how long jobs may keep the models out while a request waits for one
   * @param loaded whether the server holds its models now; empty when it doesn't answer
   * @param letGo asks the server to give its memory back now (it may not know how)
   */
  public record Settings(
      String what,
      Supplier<List<String>> backends,
      Supplier<List<Target>> others,
      Supplier<Duration> releaseAfter,
      Supplier<Duration> maxHold,
      Supplier<Optional<Boolean>> loaded,
      Runnable letGo) {}

  /** A backend whose model is out, and the reservation that keeps it out of use. */
  private record Held(BackendEntry backend, NodeGate.Permit reservation) {}

  private enum Phase {
    /** The models are in use. */
    IDLE,
    /** A first job is making room; the others wait for it. */
    CLEARING,
    /** The models are out. */
    HELD
  }

  private final Settings settings;
  private final BackendRegistry registry;
  private final BackendHealthMonitor monitor;
  private final ModelWarmupService warmup;
  private final NodeGates gates;
  private final HttpClient http;
  private final Clock clock;
  private final ObjectMapper mapper = new ObjectMapper();

  private final ReentrantLock lock = new ReentrantLock();
  private final Condition changed = lock.newCondition();

  private Phase phase = Phase.IDLE;

  /** The backends whose models are out of memory now. */
  private List<Held> held = List.of();

  private int inFlight;
  private Instant lastJob = Instant.EPOCH;

  /** When the models went out. */
  private Instant since = Instant.EPOCH;

  /**
   * Creates the swap.
   *
   * @param settings what to unload, and when to load it again
   * @param registry the backends
   * @param monitor warms unloaded models again, unless told to hold
   * @param warmup loads a model again
   * @param gates the nodes' lines: a model that is out is out of use there
   * @param http the client that reaches Ollama
   * @param clock the clock the release time is measured by
   */
  public ModelSwap(
      final Settings settings,
      final BackendRegistry registry,
      final BackendHealthMonitor monitor,
      final ModelWarmupService warmup,
      final NodeGates gates,
      final HttpClient http,
      final Clock clock) {
    this.settings = settings;
    this.registry = registry;
    this.monitor = monitor;
    this.warmup = warmup;
    this.gates = gates;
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

  /**
   * A job is about to start: the models leave memory, if they haven't already. Waits while another
   * job makes room, and while requests that wait for the models are let through first. Every call
   * that returns is matched by one {@link #end}.
   *
   * @throws NodeBusyException when a model's requests in flight weren't done in time
   * @throws InterruptedException when interrupted while waiting
   */
  public void begin() throws InterruptedException {
    lock.lock();
    try {
      while (phase != Phase.IDLE) {
        if (phase == Phase.HELD && !yields()) {
          inFlight++;
          return;
        }
        // A second at a time: a waiting request that gives up changes the answer with no signal.
        final boolean signalled = changed.await(1, TimeUnit.SECONDS);
        log.trace("{}: waiting for room (signalled: {})", settings.what(), signalled);
      }
      phase = Phase.CLEARING;
    } finally {
      lock.unlock();
    }
    // Outside the lock: waiting for a model's requests and unloading it take a while.
    final List<BackendEntry> backends = backends();
    final List<Target> others = settings.others().get();
    if (backends.isEmpty() && others.isEmpty()) {
      become(Phase.IDLE, List.of(), 1);
      return;
    }
    final List<Held> out = new ArrayList<>();
    try {
      for (final BackendEntry b : backends) {
        out.add(new Held(b, gates.reserve(b.url(), b.defaultModel(), Priority.BACKGROUND)));
        monitor.hold(b.url(), b.defaultModel());
      }
    } catch (InterruptedException | RuntimeException e) {
      for (final Held h : out) {
        monitor.resume(h.backend().url(), h.backend().defaultModel());
        h.reservation().close();
      }
      become(Phase.IDLE, List.of(), 0);
      throw e;
    }
    for (final Held h : out) unload(h.backend().url(), h.backend().defaultModel());
    for (final Target t : others) unload(t.url(), t.model());
    become(Phase.HELD, out, 1);
  }

  /** A job is done, well or not. */
  public void end() {
    lock.lock();
    try {
      inFlight--;
      lastJob = clock.instant();
      changed.signalAll();
    } finally {
      lock.unlock();
    }
  }

  /**
   * Puts the backends' models back in use and loads them again once the server has given its memory
   * back. While a request waits for one of them and no job is in flight, the server is asked to
   * give it back now.
   */
  public void release() {
    final boolean wanted;
    lock.lock();
    try {
      if (phase != Phase.HELD || inFlight > 0) return;
      wanted = wanted();
    } finally {
      lock.unlock();
    }
    // Outside the lock: the server may take seconds to answer.
    if (wanted) settings.letGo().run();
    final boolean loaded = settings.loaded().get().orElse(false);
    lock.lock();
    try {
      if (phase != Phase.HELD || inFlight > 0) return;
      final boolean overdue =
          !clock.instant().isBefore(lastJob.plus(settings.releaseAfter().get()));
      if (!overdue && loaded) return;
      for (final Held h : held) {
        final BackendEntry b = h.backend();
        log.info(
            "{}: done with {} on {} (server past its release time: {})",
            settings.what(),
            b.defaultModel(),
            b.url(),
            overdue);
        monitor.resume(b.url(), b.defaultModel());
        h.reservation().close();
        // Another swap may still need the model out (a song and a picture share a machine).
        if (monitor.held(b.url(), b.defaultModel())) continue;
        warmup.rewarm(b);
      }
      held = List.of();
      phase = Phase.IDLE;
      changed.signalAll();
    } finally {
      lock.unlock();
    }
  }

  /**
   * At startup: when the server holds its models (a job from before a restart, or one the router
   * never knew of), the backends' models are held out as if a job had just ended, so the startup
   * warmup and the health probes leave them unloaded until the server is done. Nothing is unloaded:
   * the models are out already, or a request has brought one back.
   *
   * @return whether the hold was taken up
   */
  public boolean adopt() {
    if (!settings.loaded().get().orElse(false)) return false;
    final List<BackendEntry> backends = backends();
    if (backends.isEmpty()) return false;
    final List<Held> out = new ArrayList<>();
    try {
      for (final BackendEntry b : backends) {
        // Nothing is in flight at startup, so this doesn't wait.
        out.add(new Held(b, gates.reserve(b.url(), b.defaultModel(), Priority.INTERACTIVE)));
        monitor.hold(b.url(), b.defaultModel());
        warmup.leaveOut(b.url(), b.defaultModel());
        log.info(
            "{}: the server holds its models: leaving {} on {} unloaded until it is done",
            settings.what(),
            b.defaultModel(),
            b.url());
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (NodeBusyException e) {
      log.warn("{}: couldn't take the hold up again -- {}", settings.what(), e.toString());
    }
    if (out.isEmpty()) return false;
    become(Phase.HELD, out, 0);
    return true;
  }

  /**
   * Whether models are out of memory now.
   *
   * @return true between the first {@link #begin} and the {@link #release} that ends it
   */
  public boolean holding() {
    lock.lock();
    try {
      return phase == Phase.HELD;
    } finally {
      lock.unlock();
    }
  }

  private void become(final Phase next, final List<Held> out, final int jobs) {
    lock.lock();
    try {
      phase = next;
      held = List.copyOf(out);
      inFlight += jobs;
      since = clock.instant();
      lastJob = since;
      changed.signalAll();
    } finally {
      lock.unlock();
    }
  }

  // Whether a new job must wait for the models to have been back in use. Lock held.
  private boolean yields() {
    if (!wanted()) return false;
    return inFlight == 0 || !clock.instant().isBefore(since.plus(settings.maxHold().get()));
  }

  // Whether a request waits for one of the models that are out. Lock held.
  private boolean wanted() {
    return held.stream()
        .anyMatch(h -> gates.queued(h.backend().url(), h.backend().defaultModel()) > 0);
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
