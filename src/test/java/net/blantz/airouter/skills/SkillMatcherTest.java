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

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.test.simple.SimpleTracer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.blantz.airouter.config.LogCapture;
import net.blantz.airouter.metrics.Spans;
import net.blantz.airouter.skills.override.Skill;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

@DisplayName("SkillMatcher")
class SkillMatcherTest {

  /** A base path with no skills on the classpath (the bundled {@code skills/} has some). */
  private static final String NO_SKILLS = "no-skills";

  /** Two topics: greeting (dimension 0) and weather (dimension 1); a "boom" prompt fails. */
  private static final class FakeEmbeddings implements EmbeddingModel {
    final AtomicInteger calls = new AtomicInteger();
    final List<String> texts = new ArrayList<>();

    @Override
    public Response<List<Embedding>> embedAll(final List<TextSegment> segments) {
      calls.addAndGet(segments.size());
      segments.forEach(s -> texts.add(s.text()));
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

  private static Skill skill(final String name, final String description) {
    return Skill.builder().name(name).description(description).content("Do " + name).build();
  }

  @Test
  @DisplayName("a skill is embedded as 'name: description', a missing description as empty")
  void aSkillIsEmbeddedAsItsNameAndDescription() {
    // Loaded skills always have a description, if an empty one; the builder gives a skill with none
    // an empty one too, so only the constructor can make one without any.
    final SkillRegistry registry = Mockito.mock(SkillRegistry.class);
    Mockito.when(registry.skills())
        .thenReturn(
            List.of(
                skill("alpha", "First skill"),
                new Skill("beta", null, "Do beta", List.of(), List.of())));

    new SkillMatcher(registry, embeddings, true, 0.5, 1, 8000);

    assertEquals(List.of("alpha: First skill", "beta: "), embeddings.texts);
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
  @DisplayName("a score equal to min-score matches")
  void aScoreEqualToTheMinimumMatches() {
    final SkillMatcher m =
        new SkillMatcher(new SkillRegistry("skills-fixtures"), embeddings, true, 1.0, 1, 8000);
    // Named: score 1.0, exactly the minimum.
    assertEquals(1, m.match("use /no-frontmatter").size());
  }

  @Test
  @DisplayName("an injection is logged, metered and tagged on the span; exactly max-chars is kept")
  void anInjectionIsLoggedMeteredAndTaggedAndASkillOfExactlyMaxCharsIsKeptWhole() {
    final Skill greeting =
        new SkillRegistry("skills-fixtures")
            .skills().stream().filter(s -> s.name().equals("greeting")).findFirst().orElseThrow();
    final String rendered = SkillRegistry.render(greeting);
    final SkillMatcher m = matcher(true, 1, rendered.length());
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    Metrics.addRegistry(meters);
    final SimpleTracer tracer = new SimpleTracer();
    Spans.use(tracer);
    final String out;
    final List<String> logged;
    try (LogCapture log = new LogCapture(SkillMatcher.class);
        Spans.OpenSpan span = Spans.open("chat")) {
      out = m.inject("use /greeting");
      logged = log.lines();
    } finally {
      Spans.use(null);
      Metrics.removeRegistry(meters);
    }
    assertAll(
        () ->
            assertTrue(out.endsWith("<skill name=\"greeting\">\n" + rendered + "\n</skill>"), out),
        () -> assertFalse(out.contains("[…truncated]")),
        () ->
            assertEquals(
                1.0,
                meters.find("router.skills.injected").tag("skill", "greeting").counter().count()),
        () -> assertEquals("greeting", tracer.onlySpan().getTags().get("skill")),
        () ->
            assertTrue(
                logged.contains("Skills: injecting [greeting (1.00)]"), () -> logged.toString()));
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
  @DisplayName(
      "no skills, a blank prompt or a failing model leave the prompt unchanged; the first two"
          + " embed nothing")
  void nothingToDo() {
    final SkillMatcher none =
        new SkillMatcher(new SkillRegistry(NO_SKILLS), embeddings, true, 0.5, 1, 8000);
    assertEquals("hello", none.inject("hello"));
    assertTrue(none.match("hello").isEmpty());
    assertEquals(0, embeddings.calls.get());

    final SkillMatcher m = matcher(true, 1, 8000);
    final int embeddedForTheSkills = embeddings.calls.get();
    assertAll(
        () -> assertEquals(" ", m.inject(" ")),
        () -> assertTrue(m.match("  ").isEmpty()),
        () -> assertTrue(m.match(null).isEmpty()),
        () -> assertEquals(embeddedForTheSkills, embeddings.calls.get()));
    assertEquals("boom", m.inject("boom"));
  }
}
