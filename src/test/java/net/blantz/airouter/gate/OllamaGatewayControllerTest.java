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
package net.blantz.airouter.gate;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static net.blantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

@DisplayName("OllamaGatewayController")
class OllamaGatewayControllerTest {

  private static final String CHAT = "{\"model\":\"coder:1\",\"stream\":true}";
  private static final String NDJSON =
      "{\"message\":{\"content\":\"he\"},\"done\":false}\n"
          + "{\"message\":{\"content\":\"llo\"},\"done\":false}\n"
          + "{\"done\":true}\n";

  private WireMockServer ollama;
  private GateProperties properties;
  private NodeGates gates;
  private OllamaGatewayController controller;
  private final ObjectMapper mapper = new ObjectMapper();

  @BeforeEach
  void setUp() {
    ollama =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    ollama.start();
    properties = new GateProperties();
    properties
        .getOllama()
        .put("ultra64", NodeGatesTest.node("http://" + LOOPBACK + ":" + ollama.port()));
    properties.getOllama().put("off", NodeGatesTest.node(""));
    final GateProperties.Limits limits = new GateProperties.Limits();
    limits.setMaxWait(Duration.ofMillis(50));
    properties.getNode().put("ultra64", limits);
    gates = new NodeGates(properties, null);
    controller = new OllamaGatewayController(properties, gates);
  }

  @AfterEach
  void tearDown() {
    ollama.stop();
  }

  private static MockHttpServletRequest request(
      final String method, final String uri, final String body) {
    final MockHttpServletRequest r = new MockHttpServletRequest(method, uri);
    if (body != null) {
      r.setContent(body.getBytes(StandardCharsets.UTF_8));
      r.setContentType("application/json");
    }
    return r;
  }

  /** A stand-in for Ollama that answers 200 to anything and keeps what it was sent. */
  @SuppressWarnings("unchecked")
  private static HttpClient answering(final List<HttpRequest> sent) throws Exception {
    final HttpResponse<InputStream> response = mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(200);
    when(response.headers())
        .thenReturn(
            HttpHeaders.of(
                Map.of("Content-Type", List.of("application/x-ndjson")), (a, b) -> true));
    when(response.body())
        .thenReturn(new ByteArrayInputStream("{\"done\":true}\n".getBytes(StandardCharsets.UTF_8)));
    final HttpClient http = mock(HttpClient.class);
    when(http.send(any(), any()))
        .thenAnswer(
            call -> {
              sent.add(call.getArgument(0));
              return response;
            });
    return http;
  }

  private JsonNode json(final MockHttpServletResponse response) throws IOException {
    return mapper.readTree(response.getContentAsByteArray());
  }

  @Test
  @DisplayName("Ai-router#11: endpoints that change a node's models are refused")
  void refusesModelChanges() throws Exception {
    for (final String path : new String[] {"pull", "create", "delete", "copy", "push", "blobs/x"}) {
      final MockHttpServletResponse res = new MockHttpServletResponse();
      controller.forward("ultra64", request("POST", "/ollama/ultra64/api/" + path, CHAT), res);
      assertEquals(403, res.getStatus(), path);
      assertEquals("not forwarded: /api/" + path, json(res).path("error").asText());
    }
    ollama.verify(0, postRequestedFor(com.github.tomakehurst.wiremock.client.WireMock.anyUrl()));
  }

  @Test
  @DisplayName("Ai-router#11: a page from another origin is refused; the router's own is not")
  void origins() throws Exception {
    ollama.stubFor(post(urlEqualTo("/api/chat")).willReturn(aResponse().withStatus(200)));
    controller.setAllowedOrigins(
        "http://Router.lan:8080/", " https://spock.lan , http://zero.lan:0 , ");
    final String[][] cases = {
      {"http://evil.example", "403"},
      {"null", "403"},
      {"http://router.lan:8080", "200"},
      {"https://spock.lan", "200"},
      {"http://router.lan:9090", "403"},
      // An allowed origin on port 0 is not the same origin without a port.
      {"http://zero.lan", "403"},
    };
    for (final String[] c : cases) {
      final MockHttpServletRequest req = request("POST", "/ollama/ultra64/api/chat", CHAT);
      req.addHeader("Origin", c[0]);
      final MockHttpServletResponse res = new MockHttpServletResponse();
      controller.forward("ultra64", req, res);
      assertEquals(Integer.parseInt(c[1]), res.getStatus(), c[0]);
    }
    // No Origin at all (git-agent, scripts) is allowed whatever the list says.
    final MockHttpServletResponse plain = new MockHttpServletResponse();
    controller.forward("ultra64", request("POST", "/ollama/ultra64/api/chat", CHAT), plain);
    assertEquals(200, plain.getStatus());
    controller.setAllowedOrigins("", "");
    final MockHttpServletRequest any = request("POST", "/ollama/ultra64/api/chat", CHAT);
    any.addHeader("Origin", "http://router.lan:8080");
    final MockHttpServletResponse refused = new MockHttpServletResponse();
    controller.forward("ultra64", any, refused);
    assertEquals(403, refused.getStatus());
  }

  @Test
  @DisplayName("Ai-router#11: a body over the limit is refused, not buffered whole")
  void oversizedBody() throws Exception {
    final MockHttpServletRequest req =
        new MockHttpServletRequest("POST", "/ollama/ultra64/api/chat");
    req.setContent(new byte[OllamaGatewayController.MAX_BODY + 1]);
    final MockHttpServletResponse res = new MockHttpServletResponse();
    controller.forward("ultra64", req, res);
    assertEquals(413, res.getStatus());

    // A body of exactly the limit is forwarded (to a stand-in: 64 MB is a lot for WireMock).
    final MockHttpServletRequest full =
        new MockHttpServletRequest("POST", "/ollama/ultra64/api/chat");
    full.setContent(new byte[OllamaGatewayController.MAX_BODY]);
    final MockHttpServletResponse forwarded = new MockHttpServletResponse();
    new OllamaGatewayController(properties, NodeGates.ungated(), answering(new ArrayList<>()))
        .forward("ultra64", full, forwarded);
    assertEquals(200, forwarded.getStatus());
  }

  @Test
  @DisplayName("a request without a body is sent without one")
  void aRequestWithoutABodyIsSentWithoutOne() throws Exception {
    final List<HttpRequest> sent = new ArrayList<>();
    new OllamaGatewayController(properties, NodeGates.ungated(), answering(sent))
        .forward(
            "ultra64",
            request("GET", "/ollama/ultra64/api/tags", null),
            new MockHttpServletResponse());
    assertEquals(1, sent.size());
    assertEquals(
        HttpRequest.BodyPublishers.noBody().getClass(),
        sent.get(0).bodyPublisher().orElseThrow().getClass());
  }

  @Test
  @DisplayName("a chat is forwarded with its body and query and streamed back unchanged")
  void forwardsChat() throws Exception {
    ollama.stubFor(
        post(urlEqualTo("/api/chat?x=1"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/x-ndjson")
                    .withBody(NDJSON)));
    final MockHttpServletRequest req = request("POST", "/ollama/ultra64/api/chat", CHAT);
    req.setQueryString("x=1");
    req.addHeader(Priority.HEADER, "background");
    final MockHttpServletResponse res = new MockHttpServletResponse();

    controller.forward("ultra64", req, res);

    assertEquals(200, res.getStatus());
    assertEquals("application/x-ndjson", res.getContentType());
    assertEquals(NDJSON, res.getContentAsString());
    assertTrue(res.isCommitted(), "each chunk is flushed to the client as it arrives");
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/chat?x=1"))
            .withHeader("Content-Type", equalTo("application/json"))
            .withRequestBody(equalToJson(CHAT)));
    assertEquals(0, gates.gate("ultra64").orElseThrow().active("coder:1"));
  }

  @Test
  @DisplayName("an Ollama error status is passed through")
  void passesErrorStatus() throws Exception {
    ollama.stubFor(
        post(urlEqualTo("/api/generate"))
            .willReturn(aResponse().withStatus(404).withBody("{\"error\":\"model not found\"}")));
    final MockHttpServletResponse res = new MockHttpServletResponse();
    controller.forward("ultra64", request("POST", "/ollama/ultra64/api/generate", CHAT), res);
    assertEquals(404, res.getStatus());
    assertEquals("model not found", json(res).path("error").asText());
  }

  @Test
  @DisplayName("tags skip the gate even when the model's slot is taken")
  void tagsUngated() throws Exception {
    ollama.stubFor(
        get(urlEqualTo("/api/tags")).willReturn(aResponse().withBody("{\"models\":[]}")));
    try (NodeGate.Permit held =
        gates.gate("ultra64").orElseThrow().acquire(null, Priority.INTERACTIVE)) {
      final MockHttpServletResponse res = new MockHttpServletResponse();
      controller.forward("ultra64", request("GET", "/ollama/ultra64/api/tags", null), res);
      assertEquals(200, res.getStatus());
      assertEquals("{\"models\":[]}", res.getContentAsString());
    }
    ollama.verify(getRequestedFor(urlEqualTo("/api/tags")));
  }

  @Test
  @DisplayName("past max wait: 503 with the node, the model and the line")
  void busy() throws Exception {
    try (NodeGate.Permit held =
        gates.gate("ultra64").orElseThrow().acquire("coder:1", Priority.INTERACTIVE)) {
      final MockHttpServletResponse res = new MockHttpServletResponse();
      controller.forward("ultra64", request("POST", "/ollama/ultra64/api/chat", CHAT), res);
      assertEquals(503, res.getStatus());
      assertEquals("application/json", res.getContentType());
      final JsonNode body = json(res);
      assertEquals("ultra64", body.path("node").asText());
      assertEquals("coder:1", body.path("model").asText());
      assertEquals(0, body.path("waiting").asInt());
      assertTrue(body.path("error").asText().startsWith("Node busy"));
    }
    assertEquals(0, ollama.getAllServeEvents().size());
  }

  @Test
  @DisplayName("interrupted while waiting: 503")
  void interruptedWaiting() throws Exception {
    try (NodeGate.Permit held =
        gates.gate("ultra64").orElseThrow().acquire("coder:1", Priority.INTERACTIVE)) {
      final MockHttpServletResponse res = new MockHttpServletResponse();
      Thread.currentThread().interrupt();
      controller.forward("ultra64", request("POST", "/ollama/ultra64/api/chat", CHAT), res);
      assertTrue(Thread.interrupted());
      assertEquals(503, res.getStatus());
      assertEquals("interrupted", json(res).path("error").asText());
    }
  }

  @Test
  @DisplayName("an unknown node, or one with a blank or no URL, is a 404")
  void unknownNode() throws Exception {
    final MockHttpServletResponse res = new MockHttpServletResponse();
    controller.forward("nope", request("GET", "/ollama/nope/api/tags", null), res);
    assertEquals(404, res.getStatus());
    assertEquals("unknown node: nope", json(res).path("error").asText());
    final MockHttpServletResponse off = new MockHttpServletResponse();
    controller.forward("off", request("GET", "/ollama/off/api/tags", null), off);
    assertEquals(404, off.getStatus());
    properties.getOllama().put("nourl", new GateProperties.OllamaNode());
    final MockHttpServletResponse noUrl = new MockHttpServletResponse();
    controller.forward("nourl", request("GET", "/ollama/nourl/api/tags", null), noUrl);
    assertEquals(404, noUrl.getStatus());
  }

  @Test
  @DisplayName("a node without a gate (no URL match) still forwards")
  void nodeWithoutGate() throws Exception {
    ollama.stubFor(get(urlEqualTo("/api/ps")).willReturn(aResponse().withBody("{}")));
    final OllamaGatewayController plain =
        new OllamaGatewayController(properties, NodeGates.ungated());
    final MockHttpServletResponse res = new MockHttpServletResponse();
    plain.forward("ultra64", request("GET", "/ollama/ultra64/api/ps", null), res);
    assertEquals(200, res.getStatus());
    // An endpoint that would wait at a gate goes straight through too.
    ollama.stubFor(post(urlEqualTo("/api/chat")).willReturn(aResponse().withBody(NDJSON)));
    final MockHttpServletResponse chat = new MockHttpServletResponse();
    plain.forward("ultra64", request("POST", "/ollama/ultra64/api/chat", CHAT), chat);
    assertEquals(200, chat.getStatus());
    assertEquals(NDJSON, chat.getContentAsString());
  }

  @Test
  @DisplayName("Ollama unreachable: 502")
  void unreachable() throws Exception {
    final HttpClient http = mock(HttpClient.class);
    when(http.send(any(), any())).thenThrow(new IOException("Connection refused"));
    final MockHttpServletResponse res = new MockHttpServletResponse();
    new OllamaGatewayController(properties, gates, http)
        .forward("ultra64", request("POST", "/ollama/ultra64/api/chat", CHAT), res);
    assertEquals(502, res.getStatus());
    assertTrue(json(res).path("error").asText().contains("Connection refused"));
    assertEquals(0, gates.gate("ultra64").orElseThrow().active("coder:1"));
  }

  @Test
  @DisplayName("interrupted during the call: 503")
  void interruptedCall() throws Exception {
    final HttpClient http = mock(HttpClient.class);
    when(http.send(any(), any())).thenThrow(new InterruptedException());
    final MockHttpServletResponse res = new MockHttpServletResponse();
    new OllamaGatewayController(properties, gates, http)
        .forward("ultra64", request("POST", "/ollama/ultra64/api/chat", CHAT), res);
    assertTrue(Thread.interrupted());
    assertEquals(503, res.getStatus());
  }

  @Test
  @DisplayName("the endpoint is the first segment after /api/")
  void endpoint() {
    assertEquals("chat", OllamaGatewayController.endpoint("/api/chat"));
    assertEquals("blobs", OllamaGatewayController.endpoint("/api/blobs/sha256-1"));
    assertEquals("other", OllamaGatewayController.endpoint("other"));
    assertEquals("", OllamaGatewayController.endpoint("/api//x"));
  }

  @Test
  @DisplayName("GET /api/gates lists every node's gate")
  void gateStatus() {
    assertEquals("ultra64", new GateStatusController(gates).gates().get(0).node());
  }
}
