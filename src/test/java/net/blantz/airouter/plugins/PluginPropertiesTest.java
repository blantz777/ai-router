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

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

@DisplayName("PluginProperties")
class PluginPropertiesTest {

  @Test
  @DisplayName("binder binds indexed entry list with relaxed names and nested headers")
  void binderBindsIndexedEntryList() {
    Map<String, Object> p = new HashMap<>();
    p.put("plugins.entries[0].name", "weather-plugin");
    p.put("plugins.entries[0].stdio-jar", "plugins/weather-plugin.jar");
    p.put("plugins.entries[1].name", "github-tools");
    p.put("plugins.entries[1].mcp-url", "https://api.githubcopilot.com");
    p.put("plugins.entries[1].enabled", "false");
    p.put("plugins.entries[1].timeout-seconds", "30");
    p.put("plugins.entries[1].headers[0]", "Authorization: Bearer ghp_x");

    PluginProperties bound =
        new Binder(new MapConfigurationPropertySource(p))
            .bind("plugins", PluginProperties.class)
            .get();

    assertAll(
        () -> assertEquals(2, bound.getEntries().size()),
        () -> assertEquals("weather-plugin", bound.getEntries().get(0).getName()),
        () -> assertEquals("plugins/weather-plugin.jar", bound.getEntries().get(0).getStdioJar()),
        () -> assertTrue(bound.getEntries().get(0).isEnabled()), // default
        () -> assertNull(bound.getEntries().get(0).getTimeoutSeconds()),
        () -> assertFalse(bound.getEntries().get(1).isEnabled()),
        () -> assertEquals(30, bound.getEntries().get(1).getTimeoutSeconds()),
        () ->
            assertEquals(
                List.of("Authorization: Bearer ghp_x"), bound.getEntries().get(1).getHeaders()));
  }

  @Test
  @DisplayName("defaults to an empty entry list")
  void defaultsEmptyEntries() {
    assertTrue(new PluginProperties().getEntries().isEmpty());
  }

  @Test
  @DisplayName("setEntries(null) is coerced to an empty list")
  void setEntriesNullCoercedToEmpty() {
    PluginProperties props = new PluginProperties();
    props.setEntries(null);
    assertTrue(props.getEntries().isEmpty());
  }

  @Test
  @DisplayName("setEntries stores the given list")
  void setEntriesStoresList() {
    PluginProperties props = new PluginProperties();
    PluginProperties.Entry e = new PluginProperties.Entry();
    props.setEntries(List.of(e));
    assertEquals(List.of(e), props.getEntries());
  }

  @Test
  @DisplayName("Entry defaults")
  void entryDefaults() {
    PluginProperties.Entry e = new PluginProperties.Entry();
    assertAll(
        () -> assertEquals("plugin", e.getName()),
        () -> assertTrue(e.isEnabled()),
        () -> assertEquals("", e.getMcpUrl()),
        () -> assertEquals("", e.getStdioJar()),
        () -> assertNull(e.getTimeoutSeconds()),
        () -> assertTrue(e.getHeaders().isEmpty()));
  }

  @Test
  @DisplayName("Entry setters and getters")
  void entrySettersAndGetters() {
    PluginProperties.Entry e = new PluginProperties.Entry();
    e.setName("weather-plugin");
    e.setEnabled(false);
    e.setMcpUrl("https://example.com");
    e.setStdioJar("plugins/weather-plugin.jar");
    e.setTimeoutSeconds(45);
    e.setHeaders(List.of("X-API-Key: secret"));
    assertAll(
        () -> assertEquals("weather-plugin", e.getName()),
        () -> assertFalse(e.isEnabled()),
        () -> assertEquals("https://example.com", e.getMcpUrl()),
        () -> assertEquals("plugins/weather-plugin.jar", e.getStdioJar()),
        () -> assertEquals(45, e.getTimeoutSeconds()),
        () -> assertEquals(List.of("X-API-Key: secret"), e.getHeaders()));
  }

  @Test
  @DisplayName("Entry setMcpUrl(null) is coerced to empty string")
  void entrySetMcpUrlNullCoercedToEmpty() {
    PluginProperties.Entry e = new PluginProperties.Entry();
    e.setMcpUrl(null);
    assertEquals("", e.getMcpUrl());
  }

  @Test
  @DisplayName("Entry setStdioJar(null) is coerced to empty string")
  void entrySetStdioJarNullCoercedToEmpty() {
    PluginProperties.Entry e = new PluginProperties.Entry();
    e.setStdioJar(null);
    assertEquals("", e.getStdioJar());
  }

  @Test
  @DisplayName("Entry setHeaders(null) is coerced to an empty list")
  void entrySetHeadersNullCoercedToEmpty() {
    PluginProperties.Entry e = new PluginProperties.Entry();
    e.setHeaders(null);
    assertTrue(e.getHeaders().isEmpty());
  }
}
