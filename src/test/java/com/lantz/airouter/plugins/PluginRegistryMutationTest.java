package com.lantz.airouter.plugins;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lantz.mcp.api.ToolDefinition;
import com.lantz.mcpclient.McpClientSupport;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class PluginRegistryMutationTest {

  @Test
  void closeAllClosesEveryClient() {
    McpClientSupport client = mock(McpClientSupport.class);
    PluginRegistry reg = registryReturning(client);
    PluginProperties.Entry entry = new PluginProperties.Entry();
    entry.setName("p");
    entry.setEnabled(true);
    entry.setMcpUrl("http://example.test");
    PluginProperties props = new PluginProperties();
    props.setEntries(new java.util.ArrayList<>(List.of(entry)));
    reg.setPluginProperties(props);
    reg.init();
    reg.closeAll();
    verify(client).close();
  }

  @Test
  void unavailableClientsToolsAreNotRegistered() {
    McpClientSupport client = mock(McpClientSupport.class);
    when(client.isAvailable()).thenReturn(false);
    when(client.buildToolDefinitions())
        .thenReturn(List.of(ToolDefinition.of("t", "d", List.of(), p -> false, (a, k) -> null)));
    PluginRegistry reg = registryReturning(client);
    PluginProperties.Entry entry = new PluginProperties.Entry();
    entry.setName("p");
    entry.setEnabled(true);
    entry.setMcpUrl("http://example.test");
    PluginProperties props = new PluginProperties();
    props.setEntries(new java.util.ArrayList<>(List.of(entry)));
    reg.setPluginProperties(props);
    reg.init();
    assertThat(reg.clients()).containsExactly(client);
    assertThat(reg.allToolDefinitions()).isEmpty();
  }

  @Test
  void realFactoriesBuildClients() {
    PluginRegistry reg = new PluginRegistry();
    McpClientSupport http =
        reg.createHttpClient("h", "http://127.0.0.1:1", Duration.ofSeconds(1), List.of());
    McpClientSupport stdio =
        reg.createStdioClient(
            "s", List.of("/nonexistent/mcp-command"), Duration.ofSeconds(1), "1.0.0");
    try {
      assertThat(http).isNotNull();
      assertThat(http.name()).isEqualTo("h");
      assertThat(stdio).isNotNull();
      assertThat(stdio.name()).isEqualTo("s");
    } finally {
      http.close();
      stdio.close();
    }
  }

  private static PluginRegistry registryReturning(final McpClientSupport client) {
    PluginRegistry reg =
        new PluginRegistry() {
          @Override
          protected McpClientSupport createHttpClient(
              final String name,
              final String baseUrl,
              final Duration timeout,
              final List<String> headers) {
            return client;
          }
        };
    reg.setToolTimeoutSeconds(5);
    reg.setClientVersion("1.0.0");
    return reg;
  }
}
