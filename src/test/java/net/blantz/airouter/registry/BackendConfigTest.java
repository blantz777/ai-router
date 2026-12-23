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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("BackendConfig")
class BackendConfigTest {

  private static BackendConfig.Entry entry(final String id, final String role, final String type) {
    final BackendConfig.Entry e = new BackendConfig.Entry();
    e.setId(id);
    e.setRole(role);
    e.setType(type);
    return e;
  }

  @Test
  @DisplayName("findById and findByRole return the first match, or empty")
  void finders() {
    final BackendConfig config = new BackendConfig();
    final BackendConfig.Entry a = entry("a", "fast", "ollama");
    final BackendConfig.Entry b = entry("b", "plan", "ollama");
    final BackendConfig.Entry c = entry("c", "plan", "openai");
    config.setBackends(List.of(a, b, c));
    assertAll(
        () -> assertSame(b, config.findById("b").orElseThrow()),
        () -> assertSame(a, config.findById("a").orElseThrow()),
        () -> assertTrue(config.findById("zz").isEmpty()),
        () -> assertSame(b, config.findByRole("plan").orElseThrow()),
        () -> assertSame(a, config.findByRole("fast").orElseThrow()),
        () -> assertTrue(config.findByRole("code").isEmpty()),
        () -> assertEquals(List.of(a, b), config.findByType("OLLAMA")));
  }

  @Test
  @DisplayName("the label falls back to the id")
  void label() {
    final BackendConfig.Entry e = entry("m4", "fast", "ollama");
    assertEquals("m4", e.getLabel());
    e.setLabel("Fast - M4");
    assertEquals("Fast - M4", e.getLabel());
  }

  @Test
  @DisplayName("toEntry copies every field")
  void toEntryCopies() {
    final BackendConfig.Entry e = entry("x", "code", "openai");
    e.setUrl("http://x");
    e.setApiKey("k");
    e.setLabel("L");
    e.setDefaultModel("m");
    e.setTimeout("30s");
    e.setNumCtx(8);
    e.setContextTokens(9);
    e.setModels(List.of("system"));
    assertEquals(
        new BackendEntry(
            "x",
            "http://x",
            BackendType.OPENAI,
            "code",
            "k",
            "L",
            "m",
            "30s",
            8,
            9,
            List.of("system")),
        e.toEntry());
  }

  @Test
  @DisplayName("toEntry fills defaults for null fields")
  void toEntryDefaults() {
    final BackendConfig.Entry e = entry("x", null, "ollama");
    e.setApiKey(null);
    e.setDefaultModel(null);
    e.setTimeout(null);
    final BackendEntry b = e.toEntry();
    assertAll(
        () -> assertEquals(BackendType.OLLAMA, b.type()),
        () -> assertEquals("fast", b.role()),
        () -> assertEquals("", b.apiKey()),
        () -> assertEquals("x", b.label()),
        () -> assertEquals("", b.defaultModel()),
        () -> assertEquals("120s", b.timeout()));
  }

  @Test
  @DisplayName("toString names id, url, type and role")
  void describes() {
    final BackendConfig.Entry e = entry("x", "plan", "ollama");
    e.setUrl("http://h");
    assertEquals(
        "BackendConfig.Entry{id='x', url='http://h', type='ollama', role='plan'}", e.toString());
  }
}
