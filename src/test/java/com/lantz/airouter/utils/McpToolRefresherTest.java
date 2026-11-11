package com.lantz.airouter.utils;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lantz.mcpclient.ExternalMcpRegistry;
import com.lantz.mcpserver.service.McpService;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

@DisplayName("McpToolRefresher")
class McpToolRefresherTest {

  @Test
  @DisplayName("a tools-changed event rebuilds the tool lists, then /mcp's tools")
  @SuppressWarnings("unchecked")
  void refreshesOnChange() {
    final ExternalMcpRegistry registry = mock(ExternalMcpRegistry.class);
    final ClusterMcpTools tools = mock(ClusterMcpTools.class);
    final McpService service = mock(McpService.class);
    final ObjectProvider<McpService> provider = mock(ObjectProvider.class);
    when(tools.getTools()).thenReturn(List.of());
    org.mockito.Mockito.doAnswer(
            inv -> {
              ((java.util.function.Consumer<McpService>) inv.getArgument(0)).accept(service);
              return null;
            })
        .when(provider)
        .ifAvailable(any());

    new McpToolRefresher(registry, tools, provider);
    final ArgumentCaptor<Runnable> listener = ArgumentCaptor.forClass(Runnable.class);
    verify(registry).addToolsChangedListener(listener.capture());
    listener.getValue().run();

    verify(tools).refresh();
    verify(service).refreshTools();
  }
}
