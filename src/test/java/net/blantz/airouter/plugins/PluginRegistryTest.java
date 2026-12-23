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
package net.blantz.airouter.plugins;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.mcp.client.McpClient;
import java.lang.reflect.Constructor;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import net.blantz.mcp.api.ToolDefinition;
import net.blantz.mcpclient.McpClientSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("PluginRegistry")
class PluginRegistryTest {

  private PluginRegistry registry;

  @BeforeEach
  void setUp() {
    registry = new PluginRegistry();
    registry.setToolTimeoutSeconds(90);
    registry.setClientVersion("1.0.0");
  }

  // ── allToolDefinitions() / clients() ──────────────────────────────────────

  @Test
  @DisplayName("allToolDefinitions is empty before init")
  void allToolDefinitionsEmptyBeforeInit() {
    assertTrue(registry.allToolDefinitions().isEmpty());
  }

  @Test
  @DisplayName("allToolDefinitions returns an unmodifiable list")
  void allToolDefinitionsUnmodifiable() {
    assertThrows(
        UnsupportedOperationException.class,
        () ->
            registry
                .allToolDefinitions()
                .add(ToolDefinition.of("t", "d", List.of(), p -> false, (a, k) -> null)));
  }

  @Test
  @DisplayName("clients is empty before init")
  void clientsEmptyBeforeInit() {
    assertTrue(registry.clients().isEmpty());
  }

  @Test
  @DisplayName("clients returns an unmodifiable list")
  void clientsUnmodifiable() {
    assertThrows(UnsupportedOperationException.class, () -> registry.clients().add(null));
  }

  // ── init(): disabled / blank entries ──────────────────────────────────────

  @Test
  @DisplayName("a disabled entry connects nothing, even with both mcp-url and stdio-jar set")
  void disabledEntryConnectsNothing() {
    PluginRegistry reg =
        newRegistry(
            (name, cmd, timeout, ver) -> {
              throw new AssertionError("createStdioClient must not be called when disabled");
            },
            (name, url, timeout, headers) -> {
              throw new AssertionError("createHttpClient must not be called when disabled");
            });
    PluginProperties.Entry entry = entry("both-off", false);
    entry.setStdioJar("plugins/weather-plugin.jar");
    entry.setMcpUrl("http://localhost:9999");
    reg.setPluginProperties(props(entry));

    assertAll(
        () -> assertDoesNotThrow(reg::init),
        () -> assertTrue(reg.clients().isEmpty()),
        () -> assertTrue(reg.allToolDefinitions().isEmpty()));
  }

  @Test
  @DisplayName("an entry with neither mcp-url nor stdio-jar connects nothing")
  void blankEntryConnectsNothing() {
    PluginRegistry reg =
        newRegistry(
            (name, cmd, timeout, ver) -> {
              throw new AssertionError("createStdioClient must not be called");
            },
            (name, url, timeout, headers) -> {
              throw new AssertionError("createHttpClient must not be called");
            });
    reg.setPluginProperties(props(entry("skill-only", true)));

    reg.init();

    assertTrue(reg.clients().isEmpty());
  }

  // ── init(): stdio ─────────────────────────────────────────────────────────

  @Test
  @DisplayName("a stdio-jar entry extracts the jar and registers its tools")
  void stdioJarEntryRegistersTools() throws Exception {
    McpClientSupport fakeAvailable = makeAvailableWithTool("forecast");
    PluginRegistry reg = newRegistry((name, cmd, timeout, ver) -> fakeAvailable, null);
    PluginProperties.Entry entry = entry("weather-plugin", true);
    entry.setStdioJar("plugins/weather-plugin.jar");
    reg.setPluginProperties(props(entry));

    reg.init();

    assertAll(
        () -> assertEquals(1, reg.clients().size()),
        () -> assertEquals(1, reg.allToolDefinitions().size()),
        () -> assertEquals("forecast", reg.allToolDefinitions().getFirst().name()));
  }

  @Test
  @DisplayName("a stdio-jar entry uses the plugin's own name, not a jar-derived name")
  void stdioJarEntryUsesConfiguredName() throws Exception {
    AtomicReference<String> capturedName = new AtomicReference<>();
    McpClientSupport fakeUnavailable = makeUnavailable("weather-plugin");
    PluginRegistry reg =
        newRegistry(
            (name, cmd, timeout, ver) -> {
              capturedName.set(name);
              return fakeUnavailable;
            },
            null);
    PluginProperties.Entry entry = entry("weather-plugin", true);
    entry.setStdioJar("plugins/weather-plugin.jar");
    reg.setPluginProperties(props(entry));

    reg.init();

    assertEquals("weather-plugin", capturedName.get());
  }

  @Test
  @DisplayName(
      "a stdio-jar entry pointing at a nonexistent classpath resource is skipped, no crash")
  void stdioJarMissingResourceSkipsAndContinues() {
    PluginRegistry reg =
        newRegistry(
            (name, cmd, timeout, ver) -> {
              throw new AssertionError("createStdioClient must not be called for a missing jar");
            },
            null);
    PluginProperties.Entry entry = entry("ghost-plugin", true);
    entry.setStdioJar("plugins/does-not-exist.jar");
    reg.setPluginProperties(props(entry));

    assertAll(() -> assertDoesNotThrow(reg::init), () -> assertTrue(reg.clients().isEmpty()));
  }

  @Test
  @DisplayName("stdio entry unavailable client is registered but contributes no tools")
  void stdioUnavailableClientNotAddedToTools() throws Exception {
    McpClientSupport unavailable = makeUnavailable("weather-plugin");
    PluginRegistry reg = newRegistry((name, cmd, timeout, ver) -> unavailable, null);
    PluginProperties.Entry entry = entry("weather-plugin", true);
    entry.setStdioJar("plugins/weather-plugin.jar");
    reg.setPluginProperties(props(entry));

    reg.init();

    assertAll(
        () -> assertEquals(1, reg.clients().size()),
        () -> assertTrue(reg.allToolDefinitions().isEmpty()));
  }

  // ── init(): http ──────────────────────────────────────────────────────────

  @Test
  @DisplayName("an mcp-url entry connects via HTTP and registers its tools")
  void httpEntryRegistersTools() throws Exception {
    McpClientSupport fakeHttp = makeAvailableWithTool("search_repos");
    PluginRegistry reg = newRegistry(null, (name, url, timeout, headers) -> fakeHttp);
    reg.setPluginProperties(props(entryWithUrl("github-tools", "https://example.com")));

    reg.init();

    assertAll(
        () -> assertEquals(1, reg.clients().size()),
        () -> assertEquals(1, reg.allToolDefinitions().size()),
        () -> assertEquals("search_repos", reg.allToolDefinitions().getFirst().name()));
  }

  @Test
  @DisplayName("http entry unavailable client is registered but contributes no tools")
  void httpUnavailableClientNotAddedToTools() {
    // A client that is down yet would still hand over tools: only a mock can be both.
    McpClientSupport unavailable = mock(McpClientSupport.class);
    when(unavailable.isAvailable()).thenReturn(false);
    lenient()
        .when(unavailable.buildToolDefinitions())
        .thenReturn(List.of(ToolDefinition.of("t", "d", List.of(), p -> false, (a, k) -> null)));
    PluginRegistry reg = newRegistry(null, (name, url, timeout, headers) -> unavailable);
    reg.setPluginProperties(props(entryWithUrl("github-tools", "https://example.com")));

    reg.init();

    assertAll(
        () -> assertEquals(List.of(unavailable), reg.clients()),
        () -> assertTrue(reg.allToolDefinitions().isEmpty()));
  }

  @Test
  @DisplayName("http entry passes headers through and inherits the global timeout when unset")
  void httpEntryPassesHeadersAndInheritsGlobalTimeout() throws Exception {
    AtomicReference<List<String>> capturedHeaders = new AtomicReference<>();
    AtomicReference<Duration> capturedTimeout = new AtomicReference<>();
    McpClientSupport fakeHttp = makeAvailableWithTool("search_repos");
    PluginRegistry reg =
        newRegistry(
            null,
            (name, url, timeout, headers) -> {
              capturedHeaders.set(headers);
              capturedTimeout.set(timeout);
              return fakeHttp;
            });
    PluginProperties.Entry entry = entryWithUrl("github-tools", "https://example.com");
    entry.setHeaders(List.of("Authorization: Bearer t"));
    reg.setPluginProperties(props(entry));

    reg.init();

    assertAll(
        () -> assertEquals(List.of("Authorization: Bearer t"), capturedHeaders.get()),
        () -> assertEquals(Duration.ofSeconds(90), capturedTimeout.get()));
  }

  @Test
  @DisplayName("http entry explicit timeout overrides the global default")
  void httpEntryExplicitTimeoutOverridesGlobal() throws Exception {
    AtomicReference<Duration> capturedTimeout = new AtomicReference<>();
    McpClientSupport fakeHttp = makeAvailableWithTool("search_repos");
    PluginRegistry reg =
        newRegistry(
            null,
            (name, url, timeout, headers) -> {
              capturedTimeout.set(timeout);
              return fakeHttp;
            });
    PluginProperties.Entry entry = entryWithUrl("github-tools", "https://example.com");
    entry.setTimeoutSeconds(30);
    reg.setPluginProperties(props(entry));

    reg.init();

    assertEquals(Duration.ofSeconds(30), capturedTimeout.get());
  }

  // ── init(): both mcp-url and stdio-jar on one entry ───────────────────────

  @Test
  @DisplayName("an entry with both mcp-url and stdio-jar connects both")
  void entryWithBothConnectsBoth() throws Exception {
    McpClientSupport fakeStdio = makeAvailableWithTool("local_tool");
    McpClientSupport fakeHttp = makeAvailableWithTool("remote_tool");
    PluginRegistry reg =
        newRegistry(
            (name, cmd, timeout, ver) -> fakeStdio, (name, url, timeout, headers) -> fakeHttp);
    PluginProperties.Entry entry = entry("dual-plugin", true);
    entry.setStdioJar("plugins/weather-plugin.jar");
    entry.setMcpUrl("https://example.com");
    reg.setPluginProperties(props(entry));

    reg.init();

    assertAll(
        () -> assertEquals(2, reg.clients().size()),
        () ->
            assertEquals(
                List.of("local_tool", "remote_tool"),
                reg.allToolDefinitions().stream().map(ToolDefinition::name).toList()));
  }

  // ── closeAll() ─────────────────────────────────────────────────────────────

  @Test
  @DisplayName("closeAll with no clients does not throw")
  void closeAllNoClientsDoesNotThrow() {
    assertDoesNotThrow(registry::closeAll);
  }

  @Test
  @DisplayName("closeAll closes each registered client")
  void closeAllClosesEachClient() {
    McpClientSupport c1 = mock(McpClientSupport.class);
    McpClientSupport c2 = mock(McpClientSupport.class);
    PluginRegistry reg =
        newRegistry(null, (name, url, timeout, headers) -> "s1".equals(name) ? c1 : c2);
    reg.setPluginProperties(
        props(
            entryWithUrl("s1", "http://example.test"), entryWithUrl("s2", "http://example.test")));
    reg.init();

    reg.closeAll();

    verify(c1).close();
    verify(c2).close();
  }

  // ── The real client factories ──────────────────────────────────────────────

  @Test
  @DisplayName("the real factories build clients under the names given, reachable or not")
  void theRealFactoriesBuildClientsUnderTheNamesGiven() {
    McpClientSupport http =
        registry.createHttpClient("h", "http://127.0.0.1:1", Duration.ofSeconds(1), List.of());
    McpClientSupport stdio =
        registry.createStdioClient(
            "s", List.of("/nonexistent/mcp-command"), Duration.ofSeconds(1), "1.0.0");
    try {
      assertAll(
          () -> assertNotNull(http),
          () -> assertEquals("h", http.name()),
          () -> assertNotNull(stdio),
          () -> assertEquals("s", stdio.name()));
    } finally {
      http.close();
      stdio.close();
    }
  }

  // ── Helpers ────────────────────────────────────────────────────────────────

  @FunctionalInterface
  private interface StdioClientFactory {
    McpClientSupport create(String name, List<String> command, Duration timeout, String version);
  }

  @FunctionalInterface
  private interface HttpClientFactory {
    McpClientSupport create(String name, String url, Duration timeout, List<String> headers);
  }

  private static PluginRegistry newRegistry(
      final StdioClientFactory stdioFactory, final HttpClientFactory httpFactory) {
    PluginRegistry reg =
        new PluginRegistry() {
          @Override
          protected McpClientSupport createStdioClient(
              String name, List<String> command, Duration timeout, String clientVersion) {
            if (stdioFactory == null) {
              throw new AssertionError("createStdioClient was not expected to be called");
            }
            return stdioFactory.create(name, command, timeout, clientVersion);
          }

          @Override
          protected McpClientSupport createHttpClient(
              String name, String baseUrl, Duration timeout, List<String> headers) {
            if (httpFactory == null) {
              throw new AssertionError("createHttpClient was not expected to be called");
            }
            return httpFactory.create(name, baseUrl, timeout, headers);
          }
        };
    reg.setToolTimeoutSeconds(90);
    reg.setClientVersion("1.0.0");
    return reg;
  }

  private static PluginProperties props(final PluginProperties.Entry... entries) {
    PluginProperties props = new PluginProperties();
    props.setEntries(new java.util.ArrayList<>(List.of(entries)));
    return props;
  }

  private static PluginProperties.Entry entry(final String name, final boolean enabled) {
    PluginProperties.Entry e = new PluginProperties.Entry();
    e.setName(name);
    e.setEnabled(enabled);
    return e;
  }

  private static PluginProperties.Entry entryWithUrl(final String name, final String url) {
    PluginProperties.Entry e = entry(name, true);
    e.setMcpUrl(url);
    return e;
  }

  private static McpClientSupport makeUnavailable(final String name) throws Exception {
    return support(name, null);
  }

  /** Makes an available McpClientSupport backed by a mock McpClient that advertises one tool. */
  private static McpClientSupport makeAvailableWithTool(final String toolName) throws Exception {
    McpClient mockClient = mock(McpClient.class);
    ToolSpecification spec = ToolSpecification.builder().name(toolName).description("desc").build();
    when(mockClient.listTools()).thenReturn(List.of(spec));

    return support("server", mockClient);
  }

  /**
   * An McpClientSupport over {@code client} (available when it isn't null), through its private
   * constructor: {@code (name, client)} since mcpclient's change of 2026-12-02, {@code (name,
   * client, available)} in the snapshot published before it.
   */
  private static McpClientSupport support(final String name, final McpClient client)
      throws Exception {
    try {
      final Constructor<McpClientSupport> c =
          McpClientSupport.class.getDeclaredConstructor(String.class, McpClient.class);
      c.setAccessible(true);
      return c.newInstance(name, client);
    } catch (NoSuchMethodException older) {
      final Constructor<McpClientSupport> c =
          McpClientSupport.class.getDeclaredConstructor(
              String.class, McpClient.class, boolean.class);
      c.setAccessible(true);
      return c.newInstance(name, client, client != null);
    }
  }
}
