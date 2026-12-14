package com.lantz.airouter.art;

import com.lantz.airouter.registry.BackendHealthMonitor;
import com.lantz.airouter.registry.BackendRegistry;
import com.lantz.airouter.registry.ModelSwap;
import com.lantz.airouter.registry.ModelWarmupService;
import java.net.http.HttpClient;
import java.time.Clock;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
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
   */
  @Autowired
  public ArtSwap(
      final ArtProperties props,
      final ArtServer server,
      final BackendRegistry registry,
      final BackendHealthMonitor monitor,
      final ModelWarmupService warmup) {
    this(props, server, registry, monitor, warmup, ModelSwap.client(), Clock.systemUTC());
  }

  /**
   * Creates the swap with its own HTTP client and clock (tests).
   *
   * @param props the {@code art.*} settings
   * @param server the art server
   * @param registry the backends
   * @param monitor warms unloaded models again, unless told to hold
   * @param warmup loads a model again
   * @param http the client that reaches Ollama
   * @param clock the clock {@code art.release-after} is measured by
   */
  ArtSwap(
      final ArtProperties props,
      final ArtServer server,
      final BackendRegistry registry,
      final BackendHealthMonitor monitor,
      final ModelWarmupService warmup,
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
                server::loaded),
            registry,
            monitor,
            warmup,
            http,
            clock);
  }

  /** A picture is about to be painted: the models leave memory, if they haven't already. */
  public void begin() {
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
   * Whether models are out of memory now.
   *
   * @return true between the first {@link #begin} and the {@link #release} that ends it
   */
  public boolean holding() {
    return swap.holding();
  }
}
