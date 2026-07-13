package com.lantz.airouter.config;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

@DisplayName("SkillsConfig")
class SkillsConfigTest {

  @Test
  @DisplayName("binder binds both indexed lists with relaxed names")
  void binderBindsBothLists() {
    Map<String, Object> p = new HashMap<>();
    p.put("skills.disabled-names[0]", "old-builtin-skill");
    p.put("skills.disabled-plugins[0]", "weather-plugin");

    SkillsConfig bound =
        new Binder(new MapConfigurationPropertySource(p)).bind("skills", SkillsConfig.class).get();

    assertAll(
        () -> assertEquals(List.of("old-builtin-skill"), bound.getDisabledNames()),
        () -> assertEquals(List.of("weather-plugin"), bound.getDisabledPlugins()));
  }

  @Test
  @DisplayName("defaults to two empty lists")
  void defaultsEmpty() {
    SkillsConfig cfg = new SkillsConfig();
    assertAll(
        () -> assertTrue(cfg.getDisabledNames().isEmpty()),
        () -> assertTrue(cfg.getDisabledPlugins().isEmpty()),
        () -> assertTrue(cfg.disabledSkillNames().isEmpty()));
  }

  @Test
  @DisplayName("setDisabledNames(null) and setDisabledPlugins(null) are coerced to empty lists")
  void nullSettersCoercedToEmpty() {
    SkillsConfig cfg = new SkillsConfig();
    cfg.setDisabledNames(null);
    cfg.setDisabledPlugins(null);
    assertAll(
        () -> assertTrue(cfg.getDisabledNames().isEmpty()),
        () -> assertTrue(cfg.getDisabledPlugins().isEmpty()));
  }

  @Test
  @DisplayName("disabledSkillNames unions both lists, deduplicated")
  void disabledSkillNamesUnionsBothLists() {
    SkillsConfig cfg = new SkillsConfig();
    cfg.setDisabledNames(List.of("skill-a", "shared-name"));
    cfg.setDisabledPlugins(List.of("plugin-b", "shared-name"));

    assertEquals(Set.of("skill-a", "plugin-b", "shared-name"), cfg.disabledSkillNames());
  }

  @Test
  @DisplayName("setters store the given lists")
  void settersStoreLists() {
    SkillsConfig cfg = new SkillsConfig();
    cfg.setDisabledNames(List.of("a"));
    cfg.setDisabledPlugins(List.of("b"));
    assertAll(
        () -> assertEquals(List.of("a"), cfg.getDisabledNames()),
        () -> assertEquals(List.of("b"), cfg.getDisabledPlugins()));
  }
}
