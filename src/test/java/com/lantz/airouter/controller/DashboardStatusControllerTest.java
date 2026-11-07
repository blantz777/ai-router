package com.lantz.airouter.controller;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.lantz.airouter.plugins.PluginRegistry;
import com.lantz.mcpclient.ExternalMcpRegistry;
import com.lantz.mcpclient.McpClientSupport;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
@DisplayName("DashboardStatusController")
class DashboardStatusControllerTest {

  @Mock private ExternalMcpRegistry mcpRegistry;
  @Mock private PluginRegistry pluginRegistry;
  @Mock private McpClientSupport mcpClient;

  private DashboardStatusController controller;

  @BeforeEach
  void setUp() {
    controller = new DashboardStatusController(mcpRegistry, pluginRegistry);
  }

  @Test
  @DisplayName("status returns map with all cluster endpoint keys (all down in test)")
  void statusContainsAllKeys() {
    when(mcpRegistry.clients()).thenReturn(List.of());
    when(pluginRegistry.clients()).thenReturn(List.of());

    Map<String, String> result = controller.status();

    assertAll(
        () -> assertNotNull(result),
        () -> assertTrue(result.containsKey("actuator")),
        () -> assertTrue(result.containsKey("ollama_m4")),
        () -> assertTrue(result.containsKey("ollama_ultra")),
        () -> assertTrue(result.containsKey("ollama_m2max")),
        () -> assertTrue(result.containsKey("tei_reranker")),
        () -> assertTrue(result.containsKey("whisper")),
        () -> assertTrue(result.containsKey("qdrant")),
        () -> assertTrue(result.containsKey("ingest_watcher")),
        () -> assertTrue(result.containsKey("searxng")));
  }

  @Test
  @DisplayName("status reports when the router started, as an ISO instant in the past")
  void statusReportsStartTime() {
    when(mcpRegistry.clients()).thenReturn(List.of());
    when(pluginRegistry.clients()).thenReturn(List.of());

    java.time.Instant started = java.time.Instant.parse(controller.status().get("router_started"));

    assertTrue(!started.isAfter(java.time.Instant.now()));
  }

  @Test
  @DisplayName("status returns 'up' or 'down' for each cluster node key")
  void nodeValuesAreUpOrDown() {
    when(mcpRegistry.clients()).thenReturn(List.of());
    when(pluginRegistry.clients()).thenReturn(List.of());

    Map<String, String> result = controller.status();
    result.remove("router_started"); // a timestamp, not a probe

    List<String> expected = List.of("up", "down");
    result.forEach(
        (key, value) ->
            assertTrue(
                expected.contains(value), key + " value should be 'up' or 'down', was: " + value));
  }

  @Test
  @DisplayName("status includes MCP client entries with 'mcp_' prefix")
  void statusIncludesMcpClients() {
    when(mcpRegistry.clients()).thenReturn(List.of(mcpClient));
    when(pluginRegistry.clients()).thenReturn(List.of());
    when(mcpClient.name()).thenReturn("testtool");
    when(mcpClient.liveStatus()).thenReturn("up [test_action]");

    Map<String, String> result = controller.status();

    assertAll(
        () -> assertTrue(result.containsKey("mcp_testtool")),
        () -> assertEquals("up [test_action]", result.get("mcp_testtool")));
  }

  @Test
  @DisplayName("status includes MCP client entry marked down when liveStatus fails")
  void statusMcpClientDown() {
    when(mcpRegistry.clients()).thenReturn(List.of(mcpClient));
    when(pluginRegistry.clients()).thenReturn(List.of());
    when(mcpClient.name()).thenReturn("failingtool");
    when(mcpClient.liveStatus()).thenThrow(new RuntimeException("connection lost"));

    Map<String, String> result = controller.status();

    assertAll(
        () -> assertTrue(result.containsKey("mcp_failingtool")),
        () -> assertEquals("down", result.get("mcp_failingtool")));
  }

  @Test
  @DisplayName("status includes plugin client entries with 'plugin_' prefix")
  void statusIncludesPluginClients() {
    when(mcpRegistry.clients()).thenReturn(List.of());
    when(pluginRegistry.clients()).thenReturn(List.of(mcpClient));
    when(mcpClient.name()).thenReturn("weather-plugin");
    when(mcpClient.liveStatus()).thenReturn("up [forecast]");

    Map<String, String> result = controller.status();

    assertAll(
        () -> assertTrue(result.containsKey("plugin_weather-plugin")),
        () -> assertEquals("up [forecast]", result.get("plugin_weather-plugin")));
  }

  @Test
  @DisplayName("status reports 'up' for nodes that respond with a < 500 status code")
  @SuppressWarnings("unchecked")
  void probeReportsUpOnSuccess() throws Exception {
    when(mcpRegistry.clients()).thenReturn(List.of());
    when(pluginRegistry.clients()).thenReturn(List.of());

    HttpClient mockHttp = mock(HttpClient.class);
    HttpResponse<Void> ok = mock(HttpResponse.class);
    when(ok.statusCode()).thenReturn(200);
    when(mockHttp.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(ok);
    ReflectionTestUtils.setField(controller, "http", mockHttp);

    Map<String, String> result = controller.status();

    assertEquals("up", result.get("qdrant"));
  }

  @Test
  @DisplayName("status reports 'down' for nodes that respond with a >= 500 status code")
  @SuppressWarnings("unchecked")
  void probeReportsDownOnServerError() throws Exception {
    when(mcpRegistry.clients()).thenReturn(List.of());
    when(pluginRegistry.clients()).thenReturn(List.of());

    HttpClient mockHttp = mock(HttpClient.class);
    HttpResponse<Void> err = mock(HttpResponse.class);
    when(err.statusCode()).thenReturn(503);
    when(mockHttp.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
        .thenReturn(err);
    ReflectionTestUtils.setField(controller, "http", mockHttp);

    Map<String, String> result = controller.status();

    assertEquals("down", result.get("actuator"));
  }

  @Test
  @DisplayName("ingestStatus returns the watcher's raw JSON body on success")
  @SuppressWarnings("unchecked")
  void ingestStatusSuccess() throws Exception {
    HttpClient mockHttp = mock(HttpClient.class);
    HttpResponse<String> ok = mock(HttpResponse.class);
    when(ok.body()).thenReturn("{\"lastRun\":\"2026-06-14\"}");
    when(mockHttp.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(ok);
    ReflectionTestUtils.setField(controller, "http", mockHttp);

    assertEquals("{\"lastRun\":\"2026-06-14\"}", controller.ingestStatus());
  }

  @Test
  @DisplayName("ingestStatus returns an empty object when the watcher is unreachable")
  @SuppressWarnings("unchecked")
  void ingestStatusFailure() throws Exception {
    HttpClient mockHttp = mock(HttpClient.class);
    when(mockHttp.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
        .thenThrow(new java.io.IOException("connection refused"));
    ReflectionTestUtils.setField(controller, "http", mockHttp);

    assertEquals("{}", controller.ingestStatus());
  }
}
