package com.lantz.airouter.skills.override;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Skills")
class SkillsTest {

  private static Skill skill(String name, String description) {
    return Skill.builder().name(name).description(description).content("body").build();
  }

  @Test
  @DisplayName("from + skills exposes the wrapped list")
  void fromAndSkills() {
    Skill a = skill("alpha", "first");
    Skills skills = Skills.from(List.of(a));
    assertEquals(List.of(a), skills.skills());
  }

  @Test
  @DisplayName("isEmpty is true for no skills and false otherwise")
  void isEmpty() {
    assertAll(
        () -> assertTrue(Skills.from(List.of()).isEmpty()),
        () -> assertFalse(Skills.from(List.of(skill("a", "d"))).isEmpty()));
  }

  @Test
  @DisplayName("find matches by name case-insensitively")
  void findCaseInsensitive() {
    Skills skills = Skills.from(List.of(skill("Greeting", "d")));
    assertAll(
        () -> assertEquals("Greeting", skills.find("greeting").orElseThrow().name()),
        () -> assertEquals("Greeting", skills.find("GREETING").orElseThrow().name()),
        () -> assertEquals("Greeting", skills.find("Greeting").orElseThrow().name()));
  }

  @Test
  @DisplayName("find returns empty when no skill matches")
  void findMiss() {
    Skills skills = Skills.from(List.of(skill("alpha", "d")));
    assertEquals(Optional.empty(), skills.find("beta"));
  }

  @Test
  @DisplayName("find tolerates a skill with a null name without matching it")
  void findWithNullName() {
    Skill nullNamed = new Skill(null, "d", "c", List.of(), List.of());
    Skills skills = Skills.from(List.of(nullNamed));
    assertTrue(skills.find("anything").isEmpty());
  }

  @Test
  @DisplayName("formatAvailableSkills renders one dash-prefixed line per skill")
  void formatAvailableSkills() {
    Skills skills = Skills.from(List.of(skill("alpha", "first"), skill("beta", "second")));
    assertEquals("- alpha: first\n- beta: second", skills.formatAvailableSkills());
  }

  @Test
  @DisplayName("formatAvailableSkills is empty when there are no skills")
  void formatAvailableSkillsEmpty() {
    assertEquals("", Skills.from(List.of()).formatAvailableSkills());
  }
}
