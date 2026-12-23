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
package net.blantz.airouter.tools;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import net.blantz.mcpclient.ExternalMcpRegistry;
import net.blantz.mcpserver.service.McpService;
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
