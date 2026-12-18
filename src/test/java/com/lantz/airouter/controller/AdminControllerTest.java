package com.lantz.airouter.controller;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.lantz.airouter.registry.BackendRegistry;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

@ExtendWith(MockitoExtension.class)
@DisplayName("AdminController")
class AdminControllerTest {

  @Mock private BackendRegistry backendRegistry;

  private AdminController controller;

  @BeforeEach
  void setUp() {
    controller = new AdminController(backendRegistry);
  }

  @Test
  @DisplayName("refresh triggers a registry refresh and returns a status summary")
  void refresh() {
    when(backendRegistry.healthSnapshot()).thenReturn(Map.of("fast", true, "plan", false));
    when(backendRegistry.allModels())
        .thenReturn(java.util.List.<String[]>of(new String[] {"qwen2.5:7b", "M4"}));

    ResponseEntity<Map<String, Object>> result = controller.refresh();

    Map<String, Object> body = result.getBody();
    assertAll(
        () -> assertEquals(HttpStatus.OK, result.getStatusCode()),
        () -> assertNotNull(body),
        () -> assertEquals(true, body.get("refreshed")),
        () -> assertNotNull(body.get("timestamp")),
        () -> {
          // How long the refresh took, in milliseconds: nothing here takes a minute.
          final long ms = (Long) body.get("durationMs");
          assertTrue(ms >= 0 && ms < 60_000, String.valueOf(ms));
        },
        () -> assertEquals(Map.of("fast", true, "plan", false), body.get("health")),
        () -> assertEquals(1, body.get("modelCount")),
        () -> verify(backendRegistry).refresh());
  }

  @Test
  @DisplayName("health returns the current registry health snapshot and model count")
  void health() {
    when(backendRegistry.healthSnapshot()).thenReturn(Map.of("fast", true));
    when(backendRegistry.allModels())
        .thenReturn(
            java.util.List.<String[]>of(
                new String[] {"qwen2.5:7b", "M4"}, new String[] {"llama3.2", "Mac Pro"}));

    ResponseEntity<Map<String, Object>> result = controller.health();

    Map<String, Object> body = result.getBody();
    assertAll(
        () -> assertEquals(HttpStatus.OK, result.getStatusCode()),
        () -> assertNotNull(body),
        () -> assertNotNull(body.get("timestamp")),
        () -> assertEquals(Map.of("fast", true), body.get("health")),
        () -> assertEquals(2, body.get("modelCount")),
        () -> verify(backendRegistry, never()).refresh());
  }
}
