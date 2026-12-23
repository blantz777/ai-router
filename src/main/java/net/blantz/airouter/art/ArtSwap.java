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
package net.blantz.airouter.art;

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
 * Makes room for the art server on the machine it shares with chat models: the 64 GB Studio, with
 * the planning and coding models. A slide's model takes about 21 GB and a cover's up to 49 GB while
 * pictures are painted; beside both chat models that pushes the machine deep into swap (measured
 * 2026-12-13). So for as long as pictures are being painted, the models of {@code
 * art.swap-backends} leave memory, and so does a model named by {@code art.unload-url} and {@code
 * art.unload-model} (the image model, when the art server shares its machine; blank otherwise). The
 * backends' models come back once no picture is in flight and the art server has given its memory
 * back (it ends itself after five idle minutes, see {@code cluster-build/ops/art}), or {@code
 * art.release-after} has passed since the last picture; a model the music swap still holds stays
 * out until that is done too. See {@link ModelSwap}.
 */
@Component
public class ArtSwap {

  private final ModelSwap swap;

  /**
   * Creates the swap.
   *
   * @param props the {@code art.*} settings
   * @param server the art server
   * @param registry the backends
   * @param monitor warms unloaded models again, unless told to hold
   * @param warmup loads a model again
   * @param gates the nodes' lines
   */
  @Autowired
  public ArtSwap(
      final ArtProperties props,
      final ArtServer server,
      final BackendRegistry registry,
      final BackendHealthMonitor monitor,
      final ModelWarmupService warmup,
      final NodeGates gates) {
    this(props, server, registry, monitor, warmup, gates, ModelSwap.client(), Clock.systemUTC());
  }

  /**
   * Creates the swap with its own HTTP client and clock (tests).
   *
   * @param props the {@code art.*} settings
   * @param server the art server
   * @param registry the backends
   * @param monitor warms unloaded models again, unless told to hold
   * @param warmup loads a model again
   * @param gates the nodes' lines
   * @param http the client that reaches Ollama
   * @param clock the clock {@code art.release-after} is measured by
   */
  ArtSwap(
      final ArtProperties props,
      final ArtServer server,
      final BackendRegistry registry,
      final BackendHealthMonitor monitor,
      final ModelWarmupService warmup,
      final NodeGates gates,
      final HttpClient http,
      final Clock clock) {
    this.swap =
        new ModelSwap(
            new ModelSwap.Settings(
                "Art",
                props::getSwapBackends,
                () ->
                    props.getUnloadUrl().isBlank() || props.getUnloadModel().isBlank()
                        ? List.of()
                        : List.of(
                            new ModelSwap.Target(props.getUnloadUrl(), props.getUnloadModel())),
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
   * A picture is about to be made: the models leave memory, if they haven't already. Waits while
   * requests that wait for those models are let through first.
   *
   * @throws net.blantz.airouter.gate.NodeBusyException when a model's requests weren't done in time
   * @throws InterruptedException when interrupted while waiting
   */
  public void begin() throws InterruptedException {
    swap.begin();
  }

  /** A picture is done, painted or not. */
  public void end() {
    swap.end();
  }

  /** Loads the backends' models again once the art server has given its memory back. */
  @Scheduled(
      initialDelayString = "${art.release-check-ms:10000}",
      fixedDelayString = "${art.release-check-ms:10000}")
  public void release() {
    swap.release();
  }

  /**
   * At startup, before the models are warmed: takes the hold up again when the server still holds
   * its models (the router was restarted during a picture).
   */
  @EventListener(ApplicationStartedEvent.class)
  public void adopt() {
    swap.adopt();
  }

  /**
   * Whether models are out of memory now.
   *
   * @return true between the first {@link #begin} and the {@link #release} that ends it
   */
  public boolean holding() {
    return swap.holding();
  }
}
