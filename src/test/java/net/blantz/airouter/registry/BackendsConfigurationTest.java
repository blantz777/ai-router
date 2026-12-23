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
package net.blantz.airouter.registry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("BackendConfig")
class BackendsConfigurationTest {

  private BackendConfig.Entry entry(String id, String type, String role) {
    BackendConfig.Entry e = new BackendConfig.Entry();
    e.setId(id);
    e.setUrl("http://" + id);
    e.setType(type);
    e.setRole(role);
    return e;
  }

  private BackendConfig build() {
    BackendConfig cfg = new BackendConfig();
    cfg.setBackends(
        new ArrayList<>(
            List.of(
                entry("macpro", "ollama", "plan"),
                entry("groq", "openai", "fast"),
                entry("mini", "ollama", "fast"))));
    return cfg;
  }

  @Test
  @DisplayName("getBackends returns the set list")
  void getSetBackends() {
    BackendConfig cfg = build();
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
    List<BackendConfig.Entry> ollama = build().findByType("OLLAMA");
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
