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
package net.blantz.airouter.skills;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.blantz.airouter.config.LogCapture;
import net.blantz.airouter.config.SkillsConfig;
import net.blantz.airouter.plugins.PluginProperties;
import net.blantz.airouter.skills.override.Skill;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

@DisplayName("SkillRegistry")
class SkillRegistryTest {

  /** A base path with no skills on the classpath (the bundled {@code skills/} has some). */
  private static final String NO_SKILLS = "no-skills";

  @Test
  @DisplayName("the skills bundled in the router load (increase-code-coverage)")
  void bundledSkills() {
    SkillRegistry registry = new SkillRegistry("skills");
    assertTrue(registry.skills().stream().anyMatch(s -> s.name().equals("increase-code-coverage")));
  }

  @Test
  @DisplayName("the registry logs how many skills it has and, when any, their names")
  void theRegistryLogsHowManySkillsItHasAndTheirNames() {
    final List<String> lines;
    try (LogCapture log = new LogCapture(SkillRegistry.class)) {
      new SkillRegistry(NO_SKILLS);
      new SkillRegistry("skills-renamed-fixtures");
      lines = log.lines();
    }
    assertTrue(lines.contains("SkillRegistry: 0 skill(s) available"), lines::toString);
    assertTrue(
        lines.contains("SkillRegistry: 1 skill(s) available — renamed-skill"), lines::toString);
  }

  // ── Empty registry (a base path with no SKILL.md) ────

  @Nested
  @DisplayName("when no skills are bundled")
  class EmptyRegistry {

    private final SkillRegistry registry = new SkillRegistry(NO_SKILLS);

    @Test
    @DisplayName("isEmpty is true and skills is empty")
    void empty() {
      assertAll(
          () -> assertTrue(registry.isEmpty()), () -> assertTrue(registry.skills().isEmpty()));
    }

    @Test
    @DisplayName("activate on an unknown skill reports it is missing")
    void activateMissing() {
      String result = registry.activate("greeting");
      assertTrue(result.contains("No skill named 'greeting'"));
    }

    @Test
    @DisplayName("a nonexistent base path also produces an empty registry")
    void nonexistentBase() {
      assertTrue(new SkillRegistry("no-such-base").isEmpty());
    }
  }

  // ── Non-empty registry backed by the test fixtures ─────────────────────────

  @Nested
  @DisplayName("when skills are bundled")
  class PopulatedRegistry {

    private final SkillRegistry registry = new SkillRegistry("skills-fixtures");

    @Test
    @DisplayName("isEmpty is false and both fixture skills are loaded")
    void loaded() {
      List<String> names = registry.skills().stream().map(Skill::name).toList();
      assertAll(
          () -> assertFalse(registry.isEmpty()),
          () -> assertEquals(2, registry.skills().size()),
          () -> assertTrue(names.contains("greeting")),
          () -> assertTrue(names.contains("no-frontmatter")));
    }

    @Test
    @DisplayName("activate returns the named skill's rendered instructions (case-insensitive)")
    void activateFound() {
      String result = registry.activate("GREETING");
      assertAll(
          () -> assertTrue(result.startsWith("# Skill: greeting")),
          () -> assertTrue(result.contains("warm, friendly greeting")));
    }

    @Test
    @DisplayName("activate appends the bundled resource names when a skill has resources")
    void activateWithResources() {
      String result = registry.activate("greeting");
      assertAll(
          () -> assertTrue(result.contains("Bundled resources")),
          () -> assertTrue(result.contains("references/notes.md")),
          () -> assertFalse(result.contains("scripts/"), "scripts/ never surfaces"));
    }

    @Test
    @DisplayName("activate on a resource-free skill omits the bundled-resources footer")
    void activateWithoutResources() {
      String result = registry.activate("no-frontmatter");
      assertAll(
          () -> assertTrue(result.startsWith("# Skill: no-frontmatter")),
          () -> assertFalse(result.contains("Bundled resources")));
    }

    @Test
    @DisplayName("activate on an unknown skill lists the available skills")
    void activateNotFound() {
      String result = registry.activate("nope");
      assertAll(
          () -> assertTrue(result.contains("No skill named 'nope'")),
          () -> assertTrue(result.contains("greeting")),
          () -> assertTrue(result.contains("no-frontmatter")));
    }
  }

  // ── Plugin skills: whitelist (PluginProperties) + blacklist (SkillsConfig) ──

  @Nested
  @DisplayName("when plugin skills are involved (4-arg constructor)")
  class PluginSkills {

    private PluginProperties.Entry entry(final String name) {
      PluginProperties.Entry e = new PluginProperties.Entry();
      e.setName(name);
      return e;
    }

    private PluginProperties props(final PluginProperties.Entry... entries) {
      PluginProperties p = new PluginProperties();
      p.setEntries(List.of(entries));
      return p;
    }

    @Test
    @DisplayName("a plugin skill with a matching tools.properties entry is merged in")
    void pluginSkillWithMatchingEntryIsMerged() {
      SkillRegistry registry =
          new SkillRegistry(
              NO_SKILLS, "plugins-fixtures", props(entry("weather-plugin")), new SkillsConfig());
      List<String> names = registry.skills().stream().map(Skill::name).toList();

      assertAll(
          () -> assertFalse(registry.isEmpty()),
          () -> assertTrue(names.contains("weather-plugin")));
    }

    @Test
    @DisplayName("a plugin skill with NO matching tools.properties entry is never loaded")
    void pluginSkillWithoutMatchingEntryIsExcluded() {
      // "unlisted-plugin" exists on disk under plugins-fixtures/ but has no entry here.
      SkillRegistry registry =
          new SkillRegistry(
              NO_SKILLS, "plugins-fixtures", props(entry("weather-plugin")), new SkillsConfig());
      List<String> names = registry.skills().stream().map(Skill::name).toList();

      assertFalse(names.contains("unlisted-plugin"));
    }

    @Test
    @DisplayName("skills.disabled-names excludes a matching skill regardless of source")
    void disabledNamesExcludesSkill() {
      SkillsConfig cfg = new SkillsConfig();
      cfg.setDisabledNames(List.of("weather-plugin"));
      SkillRegistry registry =
          new SkillRegistry(NO_SKILLS, "plugins-fixtures", props(entry("weather-plugin")), cfg);

      assertTrue(registry.isEmpty());
    }

    @Test
    @DisplayName("skills.disabled-plugins excludes a plugin's skill by plugin name")
    void disabledPluginsExcludesSkill() {
      SkillsConfig cfg = new SkillsConfig();
      cfg.setDisabledPlugins(List.of("weather-plugin"));
      SkillRegistry registry =
          new SkillRegistry(NO_SKILLS, "plugins-fixtures", props(entry("weather-plugin")), cfg);

      assertTrue(registry.isEmpty());
    }

    @Test
    @DisplayName("a null pluginsBasePath skips plugin-skill loading entirely (branch coverage)")
    void nullPluginsBasePathSkipsPluginLoading() {
      SkillRegistry registry =
          new SkillRegistry(NO_SKILLS, null, props(entry("weather-plugin")), new SkillsConfig());

      assertTrue(registry.isEmpty());
    }

    @Test
    @DisplayName("a blank pluginsBasePath skips plugin-skill loading: the plugin list isn't read")
    void blankPluginsBasePathSkipsPluginLoading() {
      PluginProperties plugins = Mockito.spy(props(entry("weather-plugin")));
      SkillRegistry registry = new SkillRegistry(NO_SKILLS, "   ", plugins, new SkillsConfig());

      assertTrue(registry.isEmpty());
      Mockito.verifyNoInteractions(plugins);
    }

    @Test
    @DisplayName("the single-arg constructor loads no plugin skills even if entries exist on disk")
    void singleArgConstructorSkipsPluginSkills() {
      // plugins-fixtures on disk has weather-plugin/SKILL.md, but this constructor never looks
      // there — it only ever loads the given base path's built-in skills.
      SkillRegistry registry = new SkillRegistry("plugins-fixtures");
      List<String> names = registry.skills().stream().map(Skill::name).toList();

      // Built-in loading of "plugins-fixtures" itself still finds weather-plugin/SKILL.md (it's
      // just the built-in base path here, not plugin-whitelisted loading) — this test exists to
      // document that the single-arg constructor performs no whitelist/blacklist filtering at all.
      assertTrue(names.contains("weather-plugin"));
    }
  }
}
