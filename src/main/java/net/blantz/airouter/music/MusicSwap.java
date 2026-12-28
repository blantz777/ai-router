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
package net.blantz.airouter.music;

import java.net.http.HttpClient;
import java.time.Clock;
import java.util.List;
import net.blantz.airouter.gate.NodeGates;
import net.blantz.airouter.registry.BackendHealthMonitor;
import net.blantz.airouter.registry.BackendRegistry;
import net.blantz.airouter.registry.ModelSwap;
import net.blantz.airouter.registry.ModelWarmupService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationStartedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Makes room for the music server on the node it shares with a chat model. ACE-Step's models take
 * about 23 GB while a song is made, and beside both of the 64 GB Studio's models that pushes the
 * machine into swap, so the model of {@code music.swap-backend} leaves memory for as long as songs
 * are being made (about 3 s to unload, the same to load again). It comes back once no song is in
 * flight and the music server has given its memory back (it restarts itself when idle, and when
 * asked to because a request waits for the model, see {@code cluster-build/ops/music}), or {@code
 * music.release-after} has passed since the last song. See {@link ModelSwap}.
 */
@Component
public class MusicSwap {

  private final ModelSwap swap;

  /**
   * Creates the swap.
   *
   * @param props the {@code music.*} settings
   * @param server the music server
   * @param registry the backends
   * @param monitor warms unloaded models again, unless told to hold
   * @param warmup loads the model again
   * @param gates the nodes' lines
   */
  @Autowired
  public MusicSwap(
      final MusicProperties props,
      final MusicServer server,
      final BackendRegistry registry,
      final BackendHealthMonitor monitor,
      final ModelWarmupService warmup,
      final NodeGates gates) {
    this(props, server, registry, monitor, warmup, gates, ModelSwap.client(), Clock.systemUTC());
  }

  /**
   * Creates the swap with its own HTTP client and clock (tests).
   *
   * @param props the {@code music.*} settings
   * @param server the music server
   * @param registry the backends
   * @param monitor warms unloaded models again, unless told to hold
   * @param warmup loads the model again
   * @param gates the nodes' lines
   * @param http the client that reaches Ollama
   * @param clock the clock {@code music.release-after} is measured by
   */
  MusicSwap(
      final MusicProperties props,
      final MusicServer server,
      final BackendRegistry registry,
      final BackendHealthMonitor monitor,
      final ModelWarmupService warmup,
      final NodeGates gates,
      final HttpClient http,
      final Clock clock) {
    this.swap =
        new ModelSwap(
            new ModelSwap.Settings(
                "Music",
                () ->
                    props.getSwapBackend().isBlank() ? List.of() : List.of(props.getSwapBackend()),
                List::of,
                props::getReleaseAfter,
                props::getMaxHold,
                server::loaded,
                server::unload),
            registry,
            monitor,
            warmup,
            gates,
            http,
            clock);
  }

  /**
   * A song is about to be made: the models leave memory, if they haven't already. Waits while
   * requests that wait for those models are let through first.
   *
   * @throws net.blantz.airouter.gate.NodeBusyException when a model's requests weren't done in time
   * @throws InterruptedException when interrupted while waiting
   */
  public void begin() throws InterruptedException {
    swap.begin();
  }

  /** A song is done, made or not. */
  public void end() {
    swap.end();
  }

  /** Loads the swap model again once the music server has given its memory back. */
  @Scheduled(
      initialDelayString = "${music.release-check-ms:10000}",
      fixedDelayString = "${music.release-check-ms:10000}")
  public void release() {
    swap.release();
  }

  /**
   * At startup, before the models are warmed: takes the hold up again when the server still holds
   * its models (the router was restarted during a song).
   */
  @EventListener(ApplicationStartedEvent.class)
  public void adopt() {
    swap.adopt();
  }

  /**
   * Whether the swap model is out of memory now.
   *
   * @return true between the first {@link #begin} and the {@link #release} that loads it again
   */
  public boolean holding() {
    return swap.holding();
  }
}
