package com.lantz.airouter.gate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

@DisplayName("OllamaGatewayController: the details")
class OllamaGatewayControllerMutationTest {

  private static final String CHAT = "{\"model\":\"coder:1\"}";

  private GateProperties properties;
  private HttpClient http;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() throws Exception {
    properties = new GateProperties();
    properties.getOllama().put("n", NodeGatesTest.node("http://10.9.9.9:11434"));
    http = mock(HttpClient.class);
    final HttpResponse<InputStream> response = mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(200);
    when(response.headers())
        .thenReturn(
            HttpHeaders.of(
                Map.of("Content-Type", List.of("application/x-ndjson")), (a, b) -> true));
    when(response.body())
        .thenReturn(new ByteArrayInputStream("{\"done\":true}\n".getBytes(StandardCharsets.UTF_8)));
    when(http.send(any(), any())).thenReturn((HttpResponse) response);
  }

  private OllamaGatewayController controller(final NodeGates gates) {
    return new OllamaGatewayController(properties, gates, http);
  }

  private static MockHttpServletRequest chat() {
    final MockHttpServletRequest r = new MockHttpServletRequest("POST", "/ollama/n/api/chat");
    r.setContent(CHAT.getBytes(StandardCharsets.UTF_8));
    return r;
  }

  @Test
  @DisplayName("a node with no URL at all is a 404")
  void nullUrl() throws Exception {
    properties.getOllama().put("nourl", new GateProperties.OllamaNode());
    final MockHttpServletResponse res = new MockHttpServletResponse();
    controller(NodeGates.ungated())
        .forward("nourl", new MockHttpServletRequest("GET", "/ollama/nourl/api/tags"), res);
    assertEquals(404, res.getStatus());
  }

  @Test
  @DisplayName("a gated endpoint on a node with no gate is forwarded")
  void gatedEndpointWithoutGate() throws Exception {
    final MockHttpServletResponse res = new MockHttpServletResponse();
    controller(NodeGates.ungated()).forward("n", chat(), res);
    assertEquals(200, res.getStatus());
    assertEquals("{\"done\":true}\n", res.getContentAsString());
  }

  @Test
  @DisplayName("each chunk is flushed to the client")
  void flushes() throws Exception {
    final MockHttpServletResponse res = new MockHttpServletResponse();
    controller(new NodeGates(properties, null)).forward("n", chat(), res);
    assertEquals(200, res.getStatus());
    assertTrue(res.isCommitted(), "flushed");
  }

  @Test
  @DisplayName("a body of exactly the limit is forwarded")
  void bodyAtTheLimit() throws Exception {
    final MockHttpServletRequest req = new MockHttpServletRequest("POST", "/ollama/n/api/chat");
    req.setContent(new byte[OllamaGatewayController.MAX_BODY]);
    final MockHttpServletResponse res = new MockHttpServletResponse();
    controller(NodeGates.ungated()).forward("n", req, res);
    assertEquals(200, res.getStatus());
  }

  @Test
  @DisplayName("a request without a body is sent without one")
  void noBody() throws Exception {
    final MockHttpServletResponse res = new MockHttpServletResponse();
    controller(NodeGates.ungated())
        .forward("n", new MockHttpServletRequest("GET", "/ollama/n/api/tags"), res);
    final ArgumentCaptor<HttpRequest> sent = ArgumentCaptor.forClass(HttpRequest.class);
    verify(http).send(sent.capture(), any());
    assertEquals(
        HttpRequest.BodyPublishers.noBody().getClass(),
        sent.getValue().bodyPublisher().orElseThrow().getClass());
  }

  @Test
  @DisplayName("an allowed origin with port 0 is not the same as one without a port")
  void portZeroOrigin() throws Exception {
    final OllamaGatewayController controller = controller(NodeGates.ungated());
    controller.setAllowedOrigins("http://a:0", "");
    final MockHttpServletRequest req = chat();
    req.addHeader("Origin", "http://a");
    final MockHttpServletResponse res = new MockHttpServletResponse();
    controller.forward("n", req, res);
    assertEquals(403, res.getStatus());
  }

  @Test
  @DisplayName("an empty first segment is an empty endpoint")
  void emptyEndpoint() {
    assertEquals("", OllamaGatewayController.endpoint("/api//x"));
  }
}
