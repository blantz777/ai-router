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
package net.blantz.airouter.skills.override;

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
