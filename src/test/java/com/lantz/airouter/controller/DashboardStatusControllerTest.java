package com.lantz.airouter.controller;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.lantz.airouter.config.DashboardProperties;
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

  private static DashboardProperties.Service service(
      String key, String probe, String link, String dashboard) {
    DashboardProperties.Service s = new DashboardProperties.Service();
    s.setKey(key);
    s.setName(key + " name");
    s.setDesc(key + " desc");
    s.setProbe(probe);
    s.setLink(link);
    s.setDashboard(dashboard);
    return s;
  }

  @BeforeEach
  void setUp() {
    // Port 9 (discard) on localhost: refused at once, so probes report "down" quickly.
    DashboardProperties props = new DashboardProperties();
    props.setServices(
        List.of(
            service("actuator", "http://127.0.0.1:9/actuator/health", null, null),
            service("qdrant", "http://127.0.0.1:9/healthz", "http://127.0.0.1:9/dashboard", null),
            service("ingest_watcher", "http://127.0.0.1:9/health", " ", "http://127.0.0.1:9/")));
    props.setIngestStatusUrl("http://127.0.0.1:9/ingest/status");
    controller = new DashboardStatusController(props, mcpRegistry, pluginRegistry);
  }

  @Test
  @DisplayName("services lists the configured cards with link fallback and optional dashboard")
  void servicesListsConfiguredCards() {
    List<Map<String, String>> cards = controller.services();

    assertAll(
        () -> assertEquals(3, cards.size()),
        () -> assertEquals("actuator", cards.get(0).get("key")),
        () -> assertEquals("actuator name", cards.get(0).get("name")),
        () -> assertEquals("actuator desc", cards.get(0).get("desc")),
        () -> assertEquals("http://127.0.0.1:9/actuator/health", cards.get(0).get("url")),
        () -> assertFalse(cards.get(0).containsKey("dashboard")),
        () -> assertEquals("http://127.0.0.1:9/dashboard", cards.get(1).get("url")),
        () -> assertEquals("http://127.0.0.1:9/health", cards.get(2).get("url")),
        () -> assertEquals("http://127.0.0.1:9/", cards.get(2).get("dashboard")));
  }

  @Test
  @DisplayName("a card with an HTTPS address carries it; a blank one is left off")
  void publicUrlOnCard() {
    DashboardProperties.Service spock = service("spock", "http://127.0.0.1:9/", null, null);
    spock.setPublicUrl("https://nas.example:8443");
    DashboardProperties.Service blank = service("blank", "http://127.0.0.1:9/", null, null);
    blank.setPublicUrl(" ");
    DashboardProperties props = new DashboardProperties();
    props.setServices(List.of(spock, blank));
    DashboardStatusController c = new DashboardStatusController(props, mcpRegistry, pluginRegistry);

    assertEquals("https://nas.example:8443", c.services().get(0).get("publicUrl"));
    assertFalse(c.services().get(1).containsKey("publicUrl"));
  }

  @Test
  @DisplayName("an app's card names its section; a blank or missing one is left off")
  void sectionOnCard() {
    DashboardProperties.Service app = service("bible", "http://127.0.0.1:9/", null, null);
    app.setSection("apps");
    DashboardProperties.Service blank = service("blank", "http://127.0.0.1:9/", null, null);
    blank.setSection(" ");
    DashboardProperties.Service none = service("none", "http://127.0.0.1:9/", null, null);
    none.setSection(null);
    none.setGate(null);
    none.setPublicUrl(null);
    DashboardProperties props = new DashboardProperties();
    props.setServices(
        List.of(app, blank, none, service("plain", "http://127.0.0.1:9/", null, null)));
    DashboardStatusController c = new DashboardStatusController(props, mcpRegistry, pluginRegistry);

    assertEquals("apps", c.services().get(0).get("section"));
    assertFalse(c.services().get(1).containsKey("section"));
    assertFalse(c.services().get(2).containsKey("section"));
    assertFalse(c.services().get(2).containsKey("gate"));
    assertFalse(c.services().get(2).containsKey("publicUrl"));
    assertFalse(c.services().get(3).containsKey("section"));
  }

  @Test
  @DisplayName("a blank dashboard link is left off the card")
  void blankDashboardLinkOmitted() {
    DashboardProperties props = new DashboardProperties();
    props.setServices(List.of(service("x", "http://127.0.0.1:9/", null, "")));
    DashboardStatusController c = new DashboardStatusController(props, mcpRegistry, pluginRegistry);

    assertFalse(c.services().get(0).containsKey("dashboard"));
    assertFalse(c.services().get(0).containsKey("gate"));
    assertFalse(c.services().get(0).containsKey("publicUrl"));
    assertEquals("", new DashboardProperties().getIngestStatusUrl());
  }

  @Test
  @DisplayName("an Ollama card names its node's gate; a blank gate is left off")
  void gateOnCard() {
    DashboardProperties.Service ollama = service("ollama", "http://127.0.0.1:9/", null, null);
    ollama.setGate("m2max");
    DashboardProperties.Service blank = service("blank", "http://127.0.0.1:9/", null, null);
    blank.setGate(" ");
    DashboardProperties props = new DashboardProperties();
    props.setServices(List.of(ollama, blank));
    DashboardStatusController c = new DashboardStatusController(props, mcpRegistry, pluginRegistry);

    assertEquals("m2max", c.services().get(0).get("gate"));
    assertFalse(c.services().get(1).containsKey("gate"));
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
        () -> assertTrue(result.containsKey("qdrant")),
        () -> assertTrue(result.containsKey("ingest_watcher")));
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

  private DashboardStatusController withInfo(String... urls) {
    DashboardProperties props = new DashboardProperties();
    List<DashboardProperties.Service> services = new java.util.ArrayList<>();
    for (int i = 0; i < urls.length; i++) {
      DashboardProperties.Service s = service("svc" + i, "http://127.0.0.1:9/h", null, null);
      s.setInfo(urls[i]);
      services.add(s);
    }
    props.setServices(services);
    return new DashboardStatusController(props, mcpRegistry, pluginRegistry);
  }

  @Test
  @DisplayName("versions: commit, dirty, times and version from each service's /actuator/info")
  @SuppressWarnings("unchecked")
  void versionsFromActuatorInfo() throws Exception {
    DashboardStatusController c =
        withInfo("http://a/actuator/info", "http://b/actuator/info", null, " ", "http://c/x");
    HttpClient mockHttp = mock(HttpClient.class);
    HttpResponse<String> full = mock(HttpResponse.class);
    when(full.statusCode()).thenReturn(200);
    when(full.body())
        .thenReturn(
            "{\"git\":{\"dirty\":\"true\",\"commit\":{\"id\":{\"abbrev\":\"4ab971c\"},"
                + "\"time\":\"2026-11-15T17:59:20Z\"}},\"build\":{\"time\":\"2026-11-15T18:20:20Z\","
                + "\"version\":\"1.0.0\"}}");
    HttpResponse<String> simple = mock(HttpResponse.class);
    when(simple.statusCode()).thenReturn(200);
    when(simple.body()).thenReturn("{\"git\":{\"commit\":{\"id\":\"abc1234\"}}}");
    HttpResponse<String> empty = mock(HttpResponse.class);
    when(empty.statusCode()).thenReturn(404);
    when(mockHttp.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
        .thenAnswer(
            inv -> {
              String host = ((HttpRequest) inv.getArgument(0)).uri().getHost();
              return switch (host) {
                case "a" -> full;
                case "b" -> simple;
                default -> empty;
              };
            });
    ReflectionTestUtils.setField(c, "http", mockHttp);

    Map<String, Map<String, String>> v = c.versions();

    assertEquals(
        Map.of(
            "commit", "4ab971c",
            "dirty", "true",
            "commitTime", "2026-11-15T17:59:20Z",
            "built", "2026-11-15T18:20:20Z",
            "version", "1.0.0"),
        v.get("svc0"));
    assertEquals(Map.of("commit", "abc1234"), v.get("svc1"));
    assertEquals(List.of("svc0", "svc1"), List.copyOf(v.keySet()));
  }

  @Test
  @DisplayName("versions: unreachable, unparsable or interrupted services are left out")
  @SuppressWarnings("unchecked")
  void versionsLeaveOutFailures() throws Exception {
    DashboardStatusController c = withInfo("http://a/i", "http://b/i", "http://c/i");
    HttpClient mockHttp = mock(HttpClient.class);
    HttpResponse<String> bad = mock(HttpResponse.class);
    when(bad.statusCode()).thenReturn(200);
    when(bad.body()).thenReturn("not json");
    when(mockHttp.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
        .thenAnswer(
            inv -> {
              String host = ((HttpRequest) inv.getArgument(0)).uri().getHost();
              if ("a".equals(host)) {
                return bad;
              }
              if ("b".equals(host)) {
                throw new java.io.IOException("refused");
              }
              throw new InterruptedException("stop");
            });
    ReflectionTestUtils.setField(c, "http", mockHttp);

    assertTrue(c.versions().isEmpty());
  }
}
