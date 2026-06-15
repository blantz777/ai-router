package com.lantz.airouter.registry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("BackendsConfiguration")
class BackendsConfigurationTest {

  private BackendProperties prop(String id, String type, String role) {
    BackendProperties p = new BackendProperties();
    p.setId(id);
    p.setUrl("http://" + id);
    p.setType(type);
    p.setRole(role);
    return p;
  }

  private BackendsConfiguration build() {
    BackendsConfiguration cfg = new BackendsConfiguration();
    cfg.setBackends(
        List.of(
            prop("macpro", "ollama", "plan"),
            prop("groq", "openai", "fast"),
            prop("mini", "ollama", "fast")));
    return cfg;
  }

  @Test
  @DisplayName("getBackends returns the set list")
  void getSetBackends() {
    BackendsConfiguration cfg = build();
    assertEquals(3, cfg.getBackends().size());
  }

  @Test
  @DisplayName("findById returns the matching backend")
  void findByIdHit() {
    assertTrue(build().findById("groq").isPresent());
    assertEquals("groq", build().findById("groq").get().getId());
  }

  @Test
  @DisplayName("findById returns empty when no match")
  void findByIdMiss() {
    assertFalse(build().findById("nope").isPresent());
  }

  @Test
  @DisplayName("findByRole returns the first backend with that role")
  void findByRoleHit() {
    assertEquals("groq", build().findByRole("fast").get().getId());
  }

  @Test
  @DisplayName("findByRole returns empty when no match")
  void findByRoleMiss() {
    assertFalse(build().findByRole("review").isPresent());
  }

  @Test
  @DisplayName("findByType matches case-insensitively and in declaration order")
  void findByTypeHit() {
    List<BackendProperties> ollama = build().findByType("OLLAMA");
    assertEquals(2, ollama.size());
    assertEquals("macpro", ollama.get(0).getId());
    assertEquals("mini", ollama.get(1).getId());
  }

  @Test
  @DisplayName("findByType returns empty list when no match")
  void findByTypeMiss() {
    assertTrue(build().findByType("gemini").isEmpty());
  }
}
