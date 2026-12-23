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
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static net.blantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.List;
import net.blantz.airouter.config.LogCapture;
import net.blantz.protocol.backend.ChatEvent;
import net.blantz.protocol.backend.ClientDisconnectedException;
import net.blantz.protocol.backend.CompletionRequest;
import net.blantz.protocol.backend.Protocol;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("CompletionService")
class CompletionServiceTest {

  private static final String TEMPLATE = "<P>{prefix}<S>{suffix}<M>";

  private WireMockServer ollama;
  private CompletionService service;
  private final List<ChatEvent> events = new ArrayList<>();

  @BeforeEach
  void setUp() {
    ollama =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    ollama.start();
    service =
        new CompletionService(
            new CompletionService.Settings(
                "http://" + LOOPBACK + ":" + ollama.port(),
                "coder:30b",
                8192,
                "30m",
                128,
                0.2,
                TEMPLATE,
                List.of("<END>"),
                10),
            HttpClient.newHttpClient());
  }

  @AfterEach
  void tearDown() {
    ollama.stop();
  }

  private static CompletionRequest fim(
      final String prefix,
      final String suffix,
      final Integer maxTokens,
      final Double temperature,
      final boolean raw) {
    return new CompletionRequest(
        Protocol.OPENAI,
        "gpt-x",
        prefix,
        suffix,
        maxTokens,
        temperature,
        List.of("\n\n"),
        true,
        raw);
  }

  private void stub(final int status, final String... lines) {
    ollama.stubFor(
        post(urlEqualTo("/api/generate"))
            .willReturn(aResponse().withStatus(status).withBody(String.join("\n", lines) + "\n")));
  }

  @Test
  @DisplayName("prompt: FIM template filled; raw prompts as is; no suffix is an empty one")
  void prompt() {
    assertAll(
        () -> assertEquals("<P>a<S>b<M>", service.prompt(fim("a", "b", null, null, false))),
        () -> assertEquals("<P>a<S><M>", service.prompt(fim("a", null, null, null, false))),
        () -> assertEquals("mine", service.prompt(fim("mine", "x", null, null, true))),
        () ->
            assertEquals(
                "<P>use {suffix} here<S>$1<M>",
                service.prompt(fim("use {suffix} here", "$1", null, null, false)),
                "the prefix and suffix are inserted literally"));
  }

  @Test
  @DisplayName("streams the model's pieces and its token count; sends raw FIM with options")
  void streams() {
    stub(
        200,
        "{\"response\":\"a \",\"done\":false}",
        "",
        "{\"response\":\"+ b\",\"done\":false}",
        "{\"response\":\"\",\"done\":true,\"eval_count\":3}");

    service.complete(fim("return ", ";", 16, 0.0, false), events::add);

    assertEquals(
        List.of(new ChatEvent.Text("a "), new ChatEvent.Text("+ b"), new ChatEvent.Done(3)),
        events);
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/generate"))
            .withRequestBody(
                equalToJson(
                    """
                    {"model":"coder:30b","prompt":"<P>return <S>;<M>","raw":true,"stream":true,
                     "keep_alive":"30m",
                     "options":{"num_ctx":8192,"num_predict":16,"temperature":0.0,
                                "stop":["<END>","\\n\\n"]}}""")));
  }

  @Test
  @DisplayName("defaults: max tokens and temperature from settings; no token count is fine")
  void defaults() {
    stub(200, "{\"response\":\"x\",\"done\":true}");
    service.complete(fim("a", "b", null, null, false), events::add);
    assertEquals(List.of(new ChatEvent.Text("x"), new ChatEvent.Done(null)), events);
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/generate"))
            .withRequestBody(
                equalToJson(
                    "{\"options\":{\"num_predict\":128,\"temperature\":0.2}}", true, true)));
  }

  @Test
  @DisplayName("the token count is the final piece's; a count on an earlier piece isn't reported")
  void theTokenCountComesFromTheFinalPiece() {
    stub(
        200,
        "{\"response\":\"a\",\"done\":false,\"eval_count\":5}",
        "{\"response\":\"\",\"done\":true}");
    service.complete(fim("a", "b", null, null, false), events::add);
    assertEquals(List.of(new ChatEvent.Text("a"), new ChatEvent.Done(null)), events);
  }

  @Test
  @DisplayName("Ollama errors: HTTP status, in-band error, unparseable body")
  void errors() {
    stub(404, "{\"error\":\"model 'coder:30b' not found\"}");
    final IllegalStateException missing =
        assertThrows(
            IllegalStateException.class,
            () -> service.complete(fim("a", "b", null, null, false), events::add));
    assertTrue(missing.getMessage().contains("not found"), missing.getMessage());

    ollama.resetAll();
    stub(200, "{\"error\":\"out of memory\"}");
    assertTrue(
        assertThrows(
                IllegalStateException.class,
                () -> service.complete(fim("a", "b", null, null, false), events::add))
            .getMessage()
            .contains("out of memory"));

    ollama.resetAll();
    stub(500, "boom");
    assertTrue(
        assertThrows(
                IllegalStateException.class,
                () -> service.complete(fim("a", "b", null, null, false), events::add))
            .getMessage()
            .contains("boom"));

    ollama.resetAll();
    // No body to quote: the status alone names the failure.
    ollama.stubFor(post(urlEqualTo("/api/generate")).willReturn(aResponse().withStatus(503)));
    assertEquals(
        "Completion model coder:30b failed: HTTP 503",
        assertThrows(
                IllegalStateException.class,
                () -> service.complete(fim("a", "b", null, null, false), events::add))
            .getMessage());
  }

  @Test
  @DisplayName("the call's duration is logged in milliseconds")
  void theDurationIsLogged() {
    stub(200, "{\"response\":\"a\",\"done\":true,\"eval_count\":1}");
    try (LogCapture log = new LogCapture(CompletionService.class)) {
      service.complete(fim("a", "b", null, null, false), events::add);
      final String line =
          log.lines().stream().filter(l -> l.startsWith("Completion ←")).findFirst().orElseThrow();
      assertTrue(Long.parseLong(line.replaceAll(".* tokens in (\\d+)ms .*", "$1")) < 10_000, line);
    }
  }

  @Test
  @DisplayName("an editor that cancels stops the call; a dead host is an error")
  void cancelAndDeadHost() {
    stub(200, "{\"response\":\"x\",\"done\":false}");
    assertThrows(
        ClientDisconnectedException.class,
        () ->
            service.complete(
                fim("a", "b", null, null, false),
                e -> {
                  throw new ClientDisconnectedException(new java.io.IOException("cancelled"));
                }));
    ollama.stop();
    assertThrows(
        IllegalStateException.class,
        () -> service.complete(fim("a", "b", null, null, false), events::add));
  }

  @Test
  @DisplayName("an interrupted call keeps the interrupt flag")
  void interrupted() {
    stub(200, "{\"response\":\"x\",\"done\":true}");
    Thread.currentThread().interrupt();
    try {
      assertThrows(
          IllegalStateException.class,
          () -> service.complete(fim("a", "b", null, null, false), events::add));
      assertTrue(Thread.interrupted(), "interrupt flag restored");
    } finally {
      Thread.interrupted();
    }
  }
}
