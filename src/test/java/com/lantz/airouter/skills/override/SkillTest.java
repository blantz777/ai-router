package com.lantz.airouter.skills.override;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Skill")
class SkillTest {

  @Test
  @DisplayName("builder populates every field")
  void builderPopulatesFields() {
    SkillResource resource = new SkillResource("references/notes.md", "body");
    Skill skill =
        Skill.builder()
            .name("docx")
            .description("Word documents")
            .content("instructions")
            .resources(List.of(resource))
            .tools("a tool")
            .build();

    assertAll(
        () -> assertEquals("docx", skill.name()),
        () -> assertEquals("Word documents", skill.description()),
        () -> assertEquals("instructions", skill.content()),
        () -> assertEquals(List.of(resource), skill.resources()),
        () -> assertEquals(List.of("a tool"), skill.tools()));
  }

  @Test
  @DisplayName("builder defaults content to empty and lists to empty")
  void builderDefaults() {
    Skill skill = Skill.builder().name("bare").description("d").build();
    assertAll(
        () -> assertEquals("", skill.content()),
        () -> assertTrue(skill.resources().isEmpty()),
        () -> assertTrue(skill.tools().isEmpty()));
  }

  @Test
  @DisplayName("canonical constructor coerces null lists to empty")
  void canonicalConstructorCoercesNulls() {
    Skill skill = new Skill("n", "d", "c", null, null);
    assertAll(
        () -> assertNotNull(skill.resources()),
        () -> assertTrue(skill.resources().isEmpty()),
        () -> assertNotNull(skill.tools()),
        () -> assertTrue(skill.tools().isEmpty()));
  }

  @Test
  @DisplayName("canonical constructor defensively copies the supplied lists")
  void canonicalConstructorDefensivelyCopies() {
    List<SkillResource> resources = new java.util.ArrayList<>(List.of(new SkillResource("a", "x")));
    Skill skill = new Skill("n", "d", "c", resources, List.of());
    resources.clear();
    assertEquals(1, skill.resources().size(), "internal copy is unaffected by external mutation");
  }
}
