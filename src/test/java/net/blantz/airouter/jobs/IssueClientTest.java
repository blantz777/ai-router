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
package net.blantz.airouter.jobs;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static net.blantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import net.blantz.airouter.jobs.JobSpec.IssueRef;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@DisplayName("IssueClient")
class IssueClientTest {

  private static final IssueRef ISSUE = new IssueRef("ai", "Ai-router", 4);
  private static final String ISSUE_PATH = "/api/v1/repos/ai/Ai-router/issues/4";

  private static WireMockServer forgejo;

  @TempDir Path dir;

  private IssueClient client;

  @BeforeAll
  static void start() {
    forgejo =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    forgejo.start();
  }

  @AfterAll
  static void stop() {
    forgejo.stop();
  }

  @BeforeEach
  void setUp() throws Exception {
    forgejo.resetAll();
    Files.writeString(dir.resolve("token"), "secret\n");
    // The base URL's trailing slash must not double the one the path starts with.
    client = new IssueClient(baseUrl() + "/", dir.resolve("token"));
  }

  private static String baseUrl() {
    return "http://" + LOOPBACK + ":" + forgejo.port();
  }

  private static void answers(final int status, final String body) {
    forgejo.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(status).withBody(body)));
  }

  @Test
  @DisplayName("state reads open or closed with a GET that carries the token and no body")
  void state() throws Exception {
    forgejo.stubFor(
        get(urlEqualTo(ISSUE_PATH))
            .inScenario("closing")
            .willReturn(aResponse().withBody("{\"state\":\"open\"}"))
            .willSetStateTo("closed"));
    forgejo.stubFor(
        get(urlEqualTo(ISSUE_PATH))
            .inScenario("closing")
            .whenScenarioStateIs("closed")
            .willReturn(aResponse().withBody("{\"state\":\"closed\"}")));
    assertEquals(IssueClient.State.OPEN, client.state(ISSUE));
    assertEquals(IssueClient.State.CLOSED, client.state(ISSUE));
    forgejo.verify(
        2,
        getRequestedFor(urlEqualTo(ISSUE_PATH))
            .withHeader("Authorization", equalTo("token secret"))
            .withHeader("Accept", equalTo("application/json"))
            .withHeader("Content-Type", absent()));
    forgejo.getAllServeEvents().forEach(e -> assertEquals(0, e.getRequest().getBody().length));
  }

  @Test
  @DisplayName("comment and addLabel POST JSON to the issue; any 2xx answer is a success")
  void writes() throws Exception {
    answers(201, "{}");
    client.comment(ISSUE, "hi");
    client.addLabel(ISSUE, "needs-you");
    forgejo.verify(
        1,
        postRequestedFor(urlEqualTo(ISSUE_PATH + "/comments"))
            .withHeader("Authorization", equalTo("token secret"))
            .withHeader("Content-Type", equalTo("application/json"))
            .withRequestBody(equalToJson("{\"body\":\"hi\"}")));
    forgejo.verify(
        1,
        postRequestedFor(urlEqualTo(ISSUE_PATH + "/labels"))
            .withHeader("Content-Type", equalTo("application/json"))
            .withRequestBody(equalToJson("{\"labels\":[\"needs-you\"]}")));
  }

  @Test
  @DisplayName("an error status is an IOException")
  void anErrorStatusIsAnIoException() {
    answers(404, "{\"state\":\"open\"}");
    final IOException e = assertThrows(IOException.class, () -> client.state(ISSUE));
    assertEquals("GET " + ISSUE_PATH + " answered 404", e.getMessage());
  }

  @Test
  @DisplayName("without a token file nothing is asked, and the error says where it should be")
  void withoutATokenNothingIsAsked() {
    answers(200, "{}");
    final Path none = dir.resolve("none");
    final IssueClient noToken = new IssueClient(baseUrl(), none);
    final IOException reading = assertThrows(IOException.class, () -> noToken.state(ISSUE));
    assertEquals("no Forgejo token at " + none, reading.getMessage());
    assertThrows(IOException.class, () -> noToken.comment(ISSUE, "x"));
    forgejo.verify(0, anyRequestedFor(anyUrl()));
  }
}
