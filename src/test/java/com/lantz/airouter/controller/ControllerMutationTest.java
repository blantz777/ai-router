package com.lantz.airouter.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.lantz.airouter.config.DashboardProperties;
import com.lantz.airouter.config.LogCapture;
import com.lantz.airouter.plugins.PluginRegistry;
import com.lantz.airouter.registry.BackendRegistry;
import com.lantz.mcpclient.ExternalMcpRegistry;
import com.lantz.mcpclient.McpClientSupport;
import java.lang.reflect.Method;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

/** Plain unit tests pinning details of the controllers. */
@DisplayName("controller details")
class ControllerMutationTest {

  @Test
  @DisplayName("refresh reports how long it took")
  void refreshDuration() {
    final BackendRegistry registry = mock(BackendRegistry.class);
    final Object ms = new AdminController(registry).refresh().getBody().get("durationMs");
    assertTrue((Long) ms >= 0 && (Long) ms < 60_000, String.valueOf(ms));
  }

  @Nested
  @DisplayName("DashboardStatusController")
  class Status {

    private final ExternalMcpRegistry mcp = mock(ExternalMcpRegistry.class);
    private final PluginRegistry plugins = mock(PluginRegistry.class);

    private DashboardStatusController controller(final DashboardProperties.Service... services) {
      final DashboardProperties props = new DashboardProperties();
      props.setServices(List.of(services));
      return new DashboardStatusController(props, mcp, plugins);
    }

    @SuppressWarnings("unchecked")
    private HttpClient answering(final int status, final String body) throws Exception {
      final HttpClient http = mock(HttpClient.class);
      final HttpResponse<String> res = mock(HttpResponse.class);
      when(res.statusCode()).thenReturn(status);
      when(res.body()).thenReturn(body);
      when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(res);
      return http;
    }

    @Test
    @DisplayName("a 500 is down")
    void serverErrorIsDown() throws Exception {
      final DashboardProperties.Service s = new DashboardProperties.Service();
      s.setKey("node");
      s.setProbe("http://127.0.0.1:9/");
      final DashboardStatusController c = controller(s);
      when(mcp.clients()).thenReturn(List.of());
      when(plugins.clients()).thenReturn(List.of());
      ReflectionTestUtils.setField(c, "http", answering(500, ""));
      assertEquals("down", c.status().get("node"));
      ReflectionTestUtils.setField(c, "http", answering(499, ""));
      assertEquals("up", c.status().get("node"));
    }

    @Test
    @DisplayName("a plugin whose live status fails is down")
    void pluginDown() {
      final McpClientSupport client = mock(McpClientSupport.class);
      when(client.name()).thenReturn("p");
      when(client.liveStatus()).thenThrow(new IllegalStateException("gone"));
      when(mcp.clients()).thenReturn(List.of());
      when(plugins.clients()).thenReturn(List.of(client));
      assertEquals("down", controller().status().get("plugin_p"));
    }

    @Test
    @DisplayName("a version leaves out blank values")
    void blankValuesLeftOut() throws Exception {
      final DashboardStatusController c = controller();
      ReflectionTestUtils.setField(
          c,
          "http",
          answering(200, "{\"git\":{\"dirty\":\"\",\"commit\":{\"id\":\"abc\",\"time\":\" \"}}}"));
      assertEquals(Map.of("commit", "abc"), c.version("http://a/actuator/info"));
    }

    @Test
    @DisplayName("an interrupted version call keeps the thread's interrupt")
    @SuppressWarnings("unchecked")
    void interrupted() throws Exception {
      final DashboardStatusController c = controller();
      final HttpClient http = mock(HttpClient.class);
      when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
          .thenThrow(new InterruptedException("stop"));
      ReflectionTestUtils.setField(c, "http", http);
      try {
        assertTrue(c.version("http://a/actuator/info").isEmpty());
        assertTrue(Thread.currentThread().isInterrupted());
      } finally {
        Thread.interrupted();
      }
    }
  }

  @Nested
  @DisplayName("ImageController")
  class Images {

    @TempDir Path dir;

    private void evict(final ImageController c) throws Exception {
      final Method m = ImageController.class.getDeclaredMethod("evictOldImages");
      m.setAccessible(true);
      m.invoke(c);
    }

    @Test
    @DisplayName("eviction skips directories, and logs only when it deleted something")
    void evictsFilesOnly() throws Exception {
      final FileTime old = FileTime.from(Instant.now().minus(Duration.ofDays(30)));
      final Path sub = Files.createDirectory(dir.resolve("sub"));
      Files.setLastModifiedTime(sub, old);
      final ImageController c = new ImageController(1, dir.toString());
      try (LogCapture log = new LogCapture(ImageController.class)) {
        evict(c);
        assertTrue(Files.isDirectory(sub));
        assertTrue(log.lines().isEmpty(), log.lines().toString());
        final Path png = Files.write(dir.resolve("a.png"), new byte[] {1});
        Files.setLastModifiedTime(png, old);
        evict(c);
        assertFalse(Files.exists(png));
        assertTrue(
            log.lines().stream().anyMatch(l -> l.startsWith("Image eviction: deleted 1")),
            log.lines().toString());
      }
    }

    @Test
    @DisplayName("eviction of a missing folder does nothing, not even a failed scan")
    void missingFolder() throws Exception {
      final ImageController c = new ImageController(1, dir.resolve("absent").toString());
      try (LogCapture log = new LogCapture(ImageController.class)) {
        evict(c);
        assertTrue(log.lines().isEmpty(), log.lines().toString());
      }
    }

    @Test
    @DisplayName("a missing image lists the folder's images when the folder exists")
    void missingImageListsFolder() throws Exception {
      Files.write(dir.resolve("b.png"), new byte[] {1});
      final ImageController c = new ImageController(1, dir.toString());
      try (LogCapture log = new LogCapture(ImageController.class)) {
        assertEquals(404, c.serveImage("none.png").getStatusCode().value());
        assertTrue(
            log.lines().stream().anyMatch(l -> l.startsWith("Available images: [b.png]")),
            log.lines().toString());
      }
    }

    @Test
    @DisplayName("the eviction runs on a daemon thread")
    void daemonThread() {
      new ImageController(1, dir.toString());
      final List<Thread> eviction =
          Thread.getAllStackTraces().keySet().stream()
              .filter(t -> "image-eviction".equals(t.getName()))
              .toList();
      assertFalse(eviction.isEmpty());
      assertTrue(eviction.stream().allMatch(Thread::isDaemon));
    }
  }
}
