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
package net.blantz.airouter.service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import net.blantz.airouter.art.ArtSwap;
import net.blantz.airouter.cloud.CloudChain;
import net.blantz.airouter.gate.BackgroundChat;
import net.blantz.airouter.gate.NodeGates;
import net.blantz.airouter.gate.Priority;
import net.blantz.airouter.music.MusicSwap;
import net.blantz.airouter.registry.BackendEntry;
import net.blantz.airouter.registry.BackendRegistry;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * The panel of the {@code fusion} alias: the models of {@code cluster.fusion.panel}, each asked
 * through its node's gate at {@code cluster.fusion.priority}, and the optional cloud member, which
 * goes through the cloud gate like every call that leaves the LAN.
 */
@Component
@EnableConfigurationProperties(FusionProperties.class)
public class FusionPanel {

  /** What a panel member is told. */
  static final String SYSTEM =
      "Answer the question accurately and directly. Be specific, and say so plainly when you are"
          + " not sure of a fact instead of guessing. No preamble.";

  /** The context sent for a backend that names none. */
  static final int DEFAULT_NUM_CTX = 8192;

  private static final double TEMPERATURE = 0.3;

  private final FusionProperties props;
  private final BackendRegistry registry;
  private final NodeGates gates;
  private final @Nullable CloudChain chain;
  private final @Nullable ArtSwap art;
  private final @Nullable MusicSwap music;

  /** Asks one model. */
  @FunctionalInterface
  public interface Asker {

    /**
     * Asks the model.
     *
     * @param prompt the question
     * @return its answer
     * @throws IOException when the call fails
     * @throws InterruptedException when interrupted while waiting or calling
     */
    String ask(String prompt) throws IOException, InterruptedException;
  }

  /**
   * One member of the panel.
   *
   * @param name what it is called in the progress lines and the closing note
   * @param asker asks it
   */
  public record Member(String name, Asker asker) {}

  /**
   * Creates the panel.
   *
   * @param props {@code cluster.fusion.*}
   * @param registry the backends, by role
   * @param gates the node gates
   * @param chain the cloud chains, for the cloud member (may be {@code null})
   * @param art the art swap (may be {@code null})
   * @param music the music swap (may be {@code null})
   */
  public FusionPanel(
      final FusionProperties props,
      final BackendRegistry registry,
      final NodeGates gates,
      final @Nullable CloudChain chain,
      final @Nullable ArtSwap art,
      final @Nullable MusicSwap music) {
    this.props = props;
    this.registry = registry;
    this.gates = gates;
    this.chain = chain;
    this.art = art;
    this.music = music;
  }

  /**
   * Whether the art or music server holds a model's memory now: a panel then would wait for a
   * machine that is not answering chat.
   *
   * @return {@code true} while pictures or music are being made
   */
  public boolean held() {
    return (art != null && art.holding()) || (music != null && music.holding());
  }

  /**
   * The members that can be asked now: one per panel role with a healthy backend (a node and model
   * named twice is asked once), then the cloud member when one is set and ready.
   *
   * @return the members, in the panel's order
   */
  public List<Member> members() {
    final List<Member> out = new ArrayList<>();
    final Set<String> seen = new HashSet<>();
    final Priority priority = Priority.fromHeader(props.getPriority());
    for (final String role : props.getPanel()) {
      final Optional<BackendEntry> found = registry.findByRole(role.strip());
      if (found.isPresent() && seen.add(found.get().url() + " " + found.get().defaultModel())) {
        out.add(local(role.strip(), found.get(), priority));
      }
    }
    final String cloud = props.getCloudMember();
    final CloudChain cloudChain = chain;
    if (cloudChain != null && !cloud.isBlank() && cloudChain.available(cloud)) {
      out.add(
          new Member("cloud", prompt -> cloudChain.generate(cloud, "fusion", prompt, null).text()));
    }
    return out;
  }

  private Member local(final String role, final BackendEntry backend, final Priority priority) {
    final BackgroundChat chat =
        new BackgroundChat(
            backend.url(),
            backend.defaultModel(),
            backend.numCtx() > 0 ? backend.numCtx() : DEFAULT_NUM_CTX,
            props.getMemberTimeout());
    chat.setNodeGates(gates);
    return new Member(
        role + " (" + backend.defaultModel() + ")",
        prompt -> chat.ask(SYSTEM, prompt, props.getMaxTokens(), priority, TEMPERATURE));
  }
}
