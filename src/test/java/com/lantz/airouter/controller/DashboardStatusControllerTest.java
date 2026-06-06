package com.lantz.airouter.controller;

import com.lantz.mcpclient.ExternalMcpRegistry;
import com.lantz.mcpclient.McpClientSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("DashboardStatusController")
class DashboardStatusControllerTest {

    @Mock private ExternalMcpRegistry mcpRegistry;
    @Mock private McpClientSupport mcpClient;

    private DashboardStatusController controller;

    @BeforeEach
    void setUp() {
        controller = new DashboardStatusController(mcpRegistry);
    }

    @Test
    @DisplayName("status returns map with all cluster endpoint keys (all down in test)")
    void statusContainsAllKeys() {
        when(mcpRegistry.clients()).thenReturn(List.of());

        Map<String, String> result = controller.status();

        assertAll(
                () -> assertNotNull(result),
                () -> assertTrue(result.containsKey("qdrant")),
                () -> assertTrue(result.containsKey("actuator")),
                () -> assertTrue(result.containsKey("ollama_m4")),
                () -> assertTrue(result.containsKey("ollama_pro")),
                () -> assertTrue(result.containsKey("ollama_mini")),
                () -> assertTrue(result.containsKey("mini1")),
                () -> assertTrue(result.containsKey("mini2"))
        );
    }

    @Test
    @DisplayName("status returns 'up' or 'down' for each cluster node key")
    void nodeValuesAreUpOrDown() {
        when(mcpRegistry.clients()).thenReturn(List.of());

        Map<String, String> result = controller.status();

        List<String> expected = List.of("up", "down");
        result.forEach((key, value) ->
                assertTrue(expected.contains(value), key + " value should be 'up' or 'down', was: " + value)
        );
    }

    @Test
    @DisplayName("status includes MCP client entries with 'mcp_' prefix")
    void statusIncludesMcpClients() {
        when(mcpRegistry.clients()).thenReturn(List.of(mcpClient));
        when(mcpClient.name()).thenReturn("testtool");
        when(mcpClient.liveStatus()).thenReturn("up [test_action]");

        Map<String, String> result = controller.status();

        assertTrue(result.containsKey("mcp_testtool"));
        assertEquals("up [test_action]", result.get("mcp_testtool"));
    }

    @Test
    @DisplayName("status includes MCP client entry marked down when liveStatus fails")
    void statusMcpClientDown() {
        when(mcpRegistry.clients()).thenReturn(List.of(mcpClient));
        when(mcpClient.name()).thenReturn("failingtool");
        when(mcpClient.liveStatus()).thenThrow(new RuntimeException("connection lost"));

        Map<String, String> result = controller.status();

        assertTrue(result.containsKey("mcp_failingtool"));
        assertEquals("down", result.get("mcp_failingtool"));
    }
}
