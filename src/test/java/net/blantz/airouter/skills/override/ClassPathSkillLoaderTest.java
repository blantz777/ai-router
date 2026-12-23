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
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

@DisplayName("ClassPathSkillLoader")
class ClassPathSkillLoaderTest {

  // ── parseManifest ──────────────────────────────────────────────────────────

  @Nested
  @DisplayName("parseManifest")
  class ParseManifest {

    @Test
    @DisplayName("full front matter yields name, description and body")
    void fullFrontMatter() {
      ClassPathSkillLoader.Parsed parsed =
          ClassPathSkillLoader.parseManifest(
              "---\nname: greeting\ndescription: Greets the user\n---\n\n# Body\n\nDo the thing.");
      assertAll(
          () -> assertEquals("greeting", parsed.name()),
          () -> assertEquals("Greets the user", parsed.description()),
          () -> assertEquals("# Body\n\nDo the thing.", parsed.content()));
    }

    @Test
    @DisplayName("quoted front-matter values are unquoted (single and double quotes)")
    void quotedValues() {
      ClassPathSkillLoader.Parsed dbl =
          ClassPathSkillLoader.parseManifest(
              "---\nname: \"docx\"\ndescription: \"Word docs\"\n---\nbody");
      ClassPathSkillLoader.Parsed sgl =
          ClassPathSkillLoader.parseManifest("---\nname: 'pdf'\ndescription: 'PDF files'\n---\nb");
      assertAll(
          () -> assertEquals("docx", dbl.name()),
          () -> assertEquals("Word docs", dbl.description()),
          () -> assertEquals("pdf", sgl.name()),
          () -> assertEquals("PDF files", sgl.description()));
    }

    @Test
    @DisplayName("missing front matter leaves name null, description empty, whole text as content")
    void missingFrontMatter() {
      ClassPathSkillLoader.Parsed parsed =
          ClassPathSkillLoader.parseManifest("# Just markdown\n\nNo front matter here.");
      assertAll(
          () -> assertNull(parsed.name()),
          () -> assertEquals("", parsed.description()),
          () -> assertEquals("# Just markdown\n\nNo front matter here.", parsed.content()));
    }

    @Test
    @DisplayName("an opening --- without a closing --- is treated as having no front matter")
    void missingClosingFence() {
      String raw = "---\nname: broken\ndescription: never closed\nstill going";
      ClassPathSkillLoader.Parsed parsed = ClassPathSkillLoader.parseManifest(raw);
      assertAll(
          () -> assertNull(parsed.name()),
          () -> assertEquals("", parsed.description()),
          () -> assertEquals(raw.strip(), parsed.content()));
    }

    @Test
    @DisplayName("body after the front matter is captured as content")
    void bodyAfterFrontMatter() {
      ClassPathSkillLoader.Parsed parsed =
          ClassPathSkillLoader.parseManifest("---\nname: x\n---\nLine one\nLine two");
      assertEquals("Line one\nLine two", parsed.content());
    }

    @Test
    @DisplayName("front matter with no body yields empty content")
    void noBody() {
      ClassPathSkillLoader.Parsed parsed =
          ClassPathSkillLoader.parseManifest("---\nname: x\ndescription: d\n---");
      assertAll(
          () -> assertEquals("x", parsed.name()),
          () -> assertEquals("d", parsed.description()),
          () -> assertEquals("", parsed.content()));
    }
  }

  // ── loadSkills over the test fixtures ──────────────────────────────────────

  @Nested
  @DisplayName("loadSkills")
  class LoadSkills {

    private List<Skill> fixtures() {
      return ClassPathSkillLoader.loadSkills("skills-fixtures");
    }

    private Optional<Skill> byName(String name) {
      return fixtures().stream().filter(s -> name.equals(s.name())).findFirst();
    }

    @Test
    @DisplayName("loads exactly the two skill directories that contain a SKILL.md")
    void loadsSkillDirsOnly() {
      List<String> names = fixtures().stream().map(Skill::name).toList();
      assertAll(
          () -> assertEquals(2, fixtures().size()),
          () -> assertTrue(names.contains("greeting")),
          () -> assertTrue(names.contains("no-frontmatter"), "name defaults to dir name"),
          () -> assertFalse(names.contains("not-a-skill"), "dir without SKILL.md is skipped"));
    }

    @Test
    @DisplayName("front-matter skill carries its parsed description and body content")
    void greetingMetadata() {
      Skill greeting = byName("greeting").orElseThrow();
      assertAll(
          () -> assertEquals("Greets the user warmly and politely", greeting.description()),
          () -> assertTrue(greeting.content().contains("warm, friendly greeting")));
    }

    @Test
    @DisplayName("no-front-matter skill defaults name to dir and leaves description empty")
    void noFrontMatterDefaults() {
      Skill plain = byName("no-frontmatter").orElseThrow();
      assertAll(
          () -> assertEquals("no-frontmatter", plain.name()),
          () -> assertEquals("", plain.description()),
          () -> assertTrue(plain.content().contains("Plain markdown skill")));
    }

    @Test
    @DisplayName("sibling files load as resources but scripts/ is excluded")
    void resourcesLoadedScriptsExcluded() {
      Skill greeting = byName("greeting").orElseThrow();
      List<String> resourceNames = greeting.resources().stream().map(SkillResource::name).toList();
      assertAll(
          () -> assertTrue(resourceNames.contains("references/notes.md"), "reference loaded"),
          () ->
              assertTrue(
                  resourceNames.stream().noneMatch(n -> n.startsWith("scripts/")),
                  "scripts/ excluded"),
          () ->
              assertTrue(
                  greeting.resources().stream()
                      .filter(r -> r.name().equals("references/notes.md"))
                      .findFirst()
                      .orElseThrow()
                      .content()
                      .contains("Supplementary reference material")));
    }

    @Test
    @DisplayName("a nonexistent base path yields an empty list rather than throwing")
    void nonexistentBaseIsEmpty() {
      assertTrue(ClassPathSkillLoader.loadSkills("no-such-base-path").isEmpty());
    }

    @Test
    @DisplayName("leading and trailing slashes in the base path are tolerated")
    void slashesTrimmed() {
      assertEquals(2, ClassPathSkillLoader.loadSkills("/skills-fixtures/").size());
    }

    @Test
    @DisplayName("resources found under a pattern that isn't their literal path belong to no skill")
    void resourcesOutsideTheBasePathBelongToNoSkill() {
      // "skills-fixtures/*" finds every fixture file, but none lies under a directory of that name.
      final ch.qos.logback.classic.Logger logger =
          (ch.qos.logback.classic.Logger)
              org.slf4j.LoggerFactory.getLogger(ClassPathSkillLoader.class);
      final ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> logs =
          new ch.qos.logback.core.read.ListAppender<>();
      logs.start();
      logger.addAppender(logs);
      try {
        assertTrue(ClassPathSkillLoader.loadSkills("skills-fixtures/*").isEmpty());
      } finally {
        logger.detachAppender(logs);
      }
      // Nor does any of them make a directory that is then skipped for want of a SKILL.md.
      assertTrue(
          logs.list.stream().noneMatch(e -> e.getFormattedMessage().contains("skipping")),
          () -> logs.list.toString());
    }
  }

  // ── Edge cases (mutation tests) ────────────────────────────────────────────

  @Nested
  @DisplayName("edge cases")
  class EdgeCases {

    @Test
    @DisplayName("a --- line later in a document without front matter is just content")
    void fenceNotAtTheStart() {
      String raw = "Title line\nname: y\n---\nbody";
      ClassPathSkillLoader.Parsed parsed = ClassPathSkillLoader.parseManifest(raw);
      assertAll(
          () -> assertNull(parsed.name()),
          () -> assertEquals("", parsed.description()),
          () -> assertEquals(raw, parsed.content()));
    }

    @Test
    @DisplayName("front-matter lines without a colon and unknown keys are ignored")
    void otherLinesIgnored() {
      ClassPathSkillLoader.Parsed parsed =
          ClassPathSkillLoader.parseManifest(
              "---\nname: x\nmetadata:\njust words\nauthor: me\n---\nbody");
      assertAll(
          () -> assertEquals("x", parsed.name()),
          () -> assertEquals("", parsed.description()),
          () -> assertEquals("body", parsed.content()));
    }

    @Test
    @DisplayName("only values wrapped in a matching pair of quotes are unquoted")
    void unquoting() {
      assertAll(
          () -> assertEquals("", describe("\"\"")),
          () -> assertEquals("", describe("''")),
          () -> assertEquals("\"", describe("\"")),
          () -> assertEquals("'", describe("'")),
          () -> assertEquals("\"abc", describe("\"abc")),
          () -> assertEquals("abc\"", describe("abc\"")),
          () -> assertEquals("'abc", describe("'abc")),
          () -> assertEquals("abc'", describe("abc'")),
          () -> assertEquals("\"abc'", describe("\"abc'")),
          () -> assertEquals("'abc\"", describe("'abc\"")),
          () -> assertEquals("a", describe("'a'")));
    }

    private String describe(String value) {
      return ClassPathSkillLoader.parseManifest("---\ndescription: " + value + "\n---\nb")
          .description();
    }

    @Test
    @DisplayName("a front-matter name wins over the directory name")
    void frontMatterNameWins() {
      List<Skill> skills = ClassPathSkillLoader.loadSkills("skills-renamed-fixtures");
      assertAll(
          () -> assertEquals(1, skills.size()),
          () -> assertEquals("renamed-skill", skills.get(0).name()),
          () -> assertEquals("Renamed body.", skills.get(0).content()));
    }

    @Test
    @DisplayName("directories are not read as files (no read warnings)")
    void directoriesSkipped() {
      ch.qos.logback.classic.Logger logger =
          (ch.qos.logback.classic.Logger)
              org.slf4j.LoggerFactory.getLogger(ClassPathSkillLoader.class);
      ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> logs =
          new ch.qos.logback.core.read.ListAppender<>();
      logs.start();
      logger.addAppender(logs);
      try {
        assertEquals(2, ClassPathSkillLoader.loadSkills("skills-fixtures").size());
      } finally {
        logger.detachAppender(logs);
      }
      assertTrue(
          logs.list.stream().noneMatch(e -> e.getMessage().contains("could not read")),
          () -> logs.list.toString());
    }
  }
}
