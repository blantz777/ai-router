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

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static net.blantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.util.List;
import java.util.Optional;
import net.blantz.airouter.art.ArtSwap;
import net.blantz.airouter.cloud.CloudChain;
import net.blantz.airouter.gate.NodeGates;
import net.blantz.airouter.music.MusicSwap;
import net.blantz.airouter.registry.BackendEntry;
import net.blantz.airouter.registry.BackendRegistry;
import net.blantz.airouter.registry.BackendType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("FusionPanel")
class FusionPanelTest {

  private static WireMockServer ollama;

  private final FusionProperties props = new FusionProperties();
  private final BackendRegistry registry = mock(BackendRegistry.class);
  private final CloudChain chain = mock(CloudChain.class);
  private final ArtSwap art = mock(ArtSwap.class);
  private final MusicSwap music = mock(MusicSwap.class);

  @BeforeAll
  static void start() {
    ollama =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    ollama.start();
  }

  @AfterAll
  static void stop() {
    ollama.stop();
  }

  @BeforeEach
  void reset() {
    ollama.resetAll();
    ollama.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(aResponse().withBody("{\"message\":{\"content\":\"Blue.\"}}")));
  }

  private static BackendEntry backend(final String role, final String model, final int numCtx) {
    return new BackendEntry(
        role,
        "http://" + LOOPBACK + ":" + ollama.port(),
        BackendType.OLLAMA,
        role,
        "",
        role,
        model,
        "60s",
        numCtx,
        0,
        List.of());
  }

  private FusionPanel panel() {
    return new FusionPanel(props, registry, NodeGates.ungated(), chain, art, music);
  }

  @Test
  @DisplayName("defaults: off, brainiac + plan + review, no cloud member, background, 3 min, 1500")
  void defaults() {
    assertFalse(props.isEnabled());
    assertEquals(List.of("brainiac", "plan", "review"), props.getPanel());
    assertEquals("", props.getCloudMember());
    assertEquals("background", props.getPriority());
    assertEquals(java.time.Duration.ofMinutes(3), props.getMemberTimeout());
    assertEquals(1500, props.getMaxTokens());
  }

  @Test
  @DisplayName("asks each role's healthy backend once, with the panel's instructions and limits")
  void locals() throws Exception {
    props.setPanel(List.of("brainiac", " plan ", "review", "gone"));
    props.setMaxTokens(700);
    when(registry.findByRole("brainiac"))
        .thenReturn(Optional.of(backend("brainiac", "big", 32768)));
    when(registry.findByRole("plan")).thenReturn(Optional.of(backend("plan", "mid", 0)));
    // The same node and model as the planner: asked once.
    when(registry.findByRole("review")).thenReturn(Optional.of(backend("review", "mid", 0)));
    when(registry.findByRole("gone")).thenReturn(Optional.empty());
    final List<FusionPanel.Member> members = panel().members();
    assertEquals(
        List.of("brainiac (big)", "plan (mid)"),
        members.stream().map(FusionPanel.Member::name).toList());
    assertEquals("Blue.", members.get(0).asker().ask("Why?"));
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(matchingJsonPath("$.model", equalTo("big")))
            .withRequestBody(matchingJsonPath("$.messages[0].content", equalTo(FusionPanel.SYSTEM)))
            .withRequestBody(matchingJsonPath("$.messages[1].content", equalTo("Why?")))
            .withRequestBody(matchingJsonPath("$.options.num_predict", equalTo("700")))
            .withRequestBody(matchingJsonPath("$.options.temperature", equalTo("0.3")))
            .withRequestBody(matchingJsonPath("$.options.num_ctx", equalTo("32768"))));
    assertEquals("Blue.", members.get(1).asker().ask("Why?"));
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(matchingJsonPath("$.model", equalTo("mid")))
            .withRequestBody(matchingJsonPath("$.options.num_ctx", equalTo("8192"))));
    verify(chain, never()).available("");
  }

  @Test
  @DisplayName("adds the cloud member only when one is set and its chain is ready")
  void cloud() throws Exception {
    props.setPanel(List.of());
    props.setCloudMember("groq");
    when(chain.available("groq")).thenReturn(false);
    assertTrue(panel().members().isEmpty());

    when(chain.available("groq")).thenReturn(true);
    when(chain.generate("groq", "fusion", "Why?", null))
        .thenReturn(new CloudChain.Answer("Scattering.", "Groq"));
    final List<FusionPanel.Member> members = panel().members();
    assertEquals(1, members.size());
    assertEquals("cloud", members.get(0).name());
    assertEquals("Scattering.", members.get(0).asker().ask("Why?"));

    props.setCloudMember(" ");
    when(chain.available(" ")).thenReturn(true);
    assertTrue(panel().members().isEmpty());
    assertTrue(
        new FusionPanel(props, registry, NodeGates.ungated(), null, art, music)
            .members()
            .isEmpty());
  }

  @Test
  @DisplayName("is held while the art or the music server holds a model")
  void held() {
    assertFalse(panel().held());
    assertFalse(new FusionPanel(props, registry, NodeGates.ungated(), chain, null, null).held());
    when(art.holding()).thenReturn(true);
    assertTrue(panel().held());
    assertFalse(new FusionPanel(props, registry, NodeGates.ungated(), chain, null, music).held());
    when(art.holding()).thenReturn(false);
    when(music.holding()).thenReturn(true);
    assertTrue(panel().held());
    assertFalse(new FusionPanel(props, registry, NodeGates.ungated(), chain, art, null).held());
  }
}
