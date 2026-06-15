package com.lantz.airouter.skills;

import static org.junit.jupiter.api.Assertions.*;

import com.lantz.airouter.skills.override.Skill;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

@DisplayName("SkillRegistry")
class SkillRegistryTest {

  // ── Empty registry (base "skills" only contains README.md → no SKILL.md) ────

  @Nested
  @DisplayName("when no skills are bundled")
  class EmptyRegistry {

    private final SkillRegistry registry = new SkillRegistry("skills");

    @Test
    @DisplayName("isEmpty is true and skills is empty")
    void empty() {
      assertAll(
          () -> assertTrue(registry.isEmpty()), () -> assertTrue(registry.skills().isEmpty()));
    }

    @Test
    @DisplayName("catalogForSystemPrompt is the empty string")
    void emptyCatalog() {
      assertEquals("", registry.catalogForSystemPrompt());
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
    @DisplayName("catalogForSystemPrompt lists each skill and the activation instruction")
    void catalog() {
      String catalog = registry.catalogForSystemPrompt();
      assertAll(
          () -> assertTrue(catalog.contains("You have access to the following skills:")),
          () -> assertTrue(catalog.contains("- greeting: Greets the user warmly and politely")),
          () -> assertTrue(catalog.contains("`activate_skill`")));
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
}
