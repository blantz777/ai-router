package com.lantz.airouter.skills;

import static org.junit.jupiter.api.Assertions.*;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("SkillMatcher")
class SkillMatcherTest {

  /** A base path with no skills on the classpath (the bundled {@code skills/} has some). */
  private static final String NO_SKILLS = "no-skills";

  /** Two topics: greeting (dimension 0) and weather (dimension 1); a "boom" prompt fails. */
  private static final class FakeEmbeddings implements EmbeddingModel {
    final AtomicInteger calls = new AtomicInteger();

    @Override
    public Response<List<Embedding>> embedAll(final List<TextSegment> segments) {
      calls.addAndGet(segments.size());
      return Response.from(
          segments.stream()
              .map(TextSegment::text)
              .map(String::toLowerCase)
              .map(
                  t -> {
                    if (t.contains("boom")) throw new IllegalStateException("model down");
                    return Embedding.from(
                        new float[] {
                          t.contains("greet") || t.contains("hello") ? 1f : 0f,
                          t.contains("weather") ? 1f : 0f,
                          0.001f
                        });
                  })
              .toList());
    }
  }

  private final FakeEmbeddings embeddings = new FakeEmbeddings();

  private SkillMatcher matcher(final boolean enabled, final int maxSkills, final int maxChars) {
    return new SkillMatcher(
        new SkillRegistry("skills-fixtures"), embeddings, enabled, 0.5, maxSkills, maxChars);
  }

  @Test
  @DisplayName("a prompt similar to a skill's description gets its instructions after the prompt")
  void similar() {
    final String out = matcher(true, 1, 8000).inject("hello there");
    assertAll(
        () -> assertTrue(out.startsWith("hello there\n\n---\n")),
        () -> assertTrue(out.contains("<skill name=\"greeting\">\n# Skill: greeting")),
        () -> assertTrue(out.contains("respond with a warm, friendly greeting")),
        () -> assertTrue(out.endsWith("</skill>")));
  }

  @Test
  @DisplayName("naming a skill (/name or the bare word) matches it whatever the similarity")
  void named() {
    final SkillMatcher m = matcher(true, 1, 8000);
    assertAll(
        () -> assertEquals(1.0, m.match("use /no-frontmatter for this").get(0).score()),
        () ->
            assertEquals("no-frontmatter", m.match("No-Frontmatter please").get(0).skill().name()),
        // "no-frontmatterx" is not the name, and "weather" isn't similar to either skill.
        () -> assertTrue(m.match("weather no-frontmatterx").isEmpty()));
  }

  @Test
  @DisplayName("an unrelated prompt is unchanged")
  void unrelated() {
    assertEquals("what's the weather", matcher(true, 1, 8000).inject("what's the weather"));
  }

  @Test
  @DisplayName("matches are best first and capped at max-skills")
  void ordering() {
    final SkillMatcher two = matcher(true, 2, 8000);
    final List<SkillMatcher.Match> both = two.match("hello, use no-frontmatter");
    assertAll(
        () -> assertEquals(2, both.size()),
        () -> assertEquals("no-frontmatter", both.get(0).skill().name()),
        () -> assertEquals("greeting", both.get(1).skill().name()),
        () -> assertEquals(1, matcher(true, 1, 8000).match("hello, use no-frontmatter").size()),
        () -> assertTrue(matcher(true, 0, 8000).match("hello").isEmpty()));
  }

  @Test
  @DisplayName("a long skill is cut at max-chars")
  void truncated() {
    final String out = matcher(true, 1, 10).inject("hello");
    assertTrue(out.contains("# Skill: g\n[…truncated]\n</skill>"));
  }

  @Test
  @DisplayName("disabled: prompts are unchanged and nothing is embedded")
  void disabled() {
    final SkillMatcher m = matcher(false, 1, 8000);
    assertAll(
        () -> assertEquals("hello", m.inject("hello")),
        () -> assertEquals(0, embeddings.calls.get()));
  }

  @Test
  @DisplayName("no skills, a blank prompt or a failing model leave the prompt unchanged")
  void nothingToDo() {
    final SkillMatcher none =
        new SkillMatcher(new SkillRegistry(NO_SKILLS), embeddings, true, 0.5, 1, 8000);
    final SkillMatcher m = matcher(true, 1, 8000);
    assertAll(
        () -> assertEquals("hello", none.inject("hello")),
        () -> assertEquals(" ", m.inject(" ")),
        () -> assertTrue(m.match(null).isEmpty()),
        () -> assertEquals("boom", m.inject("boom")));
  }
}
