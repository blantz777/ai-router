package com.lantz.airouter.skills.override;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("SkillResource")
class SkillResourceTest {

  @Test
  @DisplayName("exposes its name and content")
  void accessors() {
    SkillResource resource = new SkillResource("references/notes.md", "the body");
    assertAll(
        () -> assertEquals("references/notes.md", resource.name()),
        () -> assertEquals("the body", resource.content()));
  }
}
