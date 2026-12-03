package com.lantz.airouter.skills;

import static org.junit.jupiter.api.Assertions.*;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.lantz.airouter.config.SkillsConfig;
import com.lantz.airouter.metrics.Spans;
import com.lantz.airouter.skills.override.Skill;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.test.simple.SimpleTracer;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;

/** What SkillMatcher embeds, its score edge, and what an injection records. */
@DisplayName("SkillMatcher and SkillRegistry: edges")
class SkillMatcherMutationTest {

  /** Embeds every text as the same vector, noting the texts. */
  private static final class RecordingEmbeddings implements EmbeddingModel {
    final List<String> texts = new ArrayList<>();

    @Override
    public Response<List<Embedding>> embedAll(final List<TextSegment> segments) {
      segments.forEach(s -> texts.add(s.text()));
      return Response.from(
          segments.stream().map(s -> Embedding.from(new float[] {0f, 1f, 0f})).toList());
    }
  }

  private final RecordingEmbeddings embeddings = new RecordingEmbeddings();

  private static SkillRegistry registryOf(final Skill... skills) {
    final SkillRegistry registry = Mockito.mock(SkillRegistry.class);
    Mockito.when(registry.skills()).thenReturn(List.of(skills));
    return registry;
  }

  private static Skill skill(final String name, final String description) {
    return Skill.builder().name(name).description(description).content("Do " + name).build();
  }

  @Test
  @DisplayName("a skill is embedded as 'name: description', a missing description as empty")
  void embeddedText() {
    new SkillMatcher(
        registryOf(skill("alpha", "First skill"), skill("beta", null)),
        embeddings,
        true,
        0.5,
        1,
        8000);
    assertEquals(List.of("alpha: First skill", "beta: "), embeddings.texts);
  }

  @Test
  @DisplayName("no skills, a null or blank prompt: nothing is embedded")
  void nothingEmbedded() {
    final SkillMatcher none = new SkillMatcher(registryOf(), embeddings, true, 0.5, 1, 8000);
    assertTrue(none.match("hello").isEmpty());
    assertTrue(embeddings.texts.isEmpty());
    final SkillMatcher one =
        new SkillMatcher(registryOf(skill("alpha", "a")), embeddings, true, 0.5, 1, 8000);
    embeddings.texts.clear();
    assertAll(
        () -> assertTrue(one.match(null).isEmpty()),
        () -> assertTrue(one.match("  ").isEmpty()),
        () -> assertTrue(embeddings.texts.isEmpty()));
  }

  @Test
  @DisplayName("a score equal to min-score matches")
  void scoreAtTheMinimum() {
    final SkillMatcher m =
        new SkillMatcher(registryOf(skill("alpha", "a")), embeddings, true, 1.0, 1, 8000);
    // Named: score 1.0, exactly the minimum.
    assertEquals(1, m.match("use /alpha").size());
  }

  @Test
  @DisplayName("an injection is logged, metered and tagged on the span; exactly max-chars is kept")
  void injectionRecorded() {
    final Skill alpha = skill("alpha", "a");
    final int length = SkillRegistry.render(alpha).length();
    final SkillMatcher m = new SkillMatcher(registryOf(alpha), embeddings, true, 0.5, 1, length);
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    Metrics.globalRegistry.clear();
    Metrics.addRegistry(meters);
    final SimpleTracer tracer = new SimpleTracer();
    Spans.use(tracer);
    final Logger logger = (Logger) LoggerFactory.getLogger(SkillMatcher.class);
    final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    logs.start();
    logger.addAppender(logs);
    final String out;
    try (Spans.OpenSpan span = Spans.open("chat")) {
      out = m.inject("use /alpha");
    } finally {
      logger.detachAppender(logs);
      Spans.use(null);
      Metrics.removeRegistry(meters);
    }
    assertAll(
        () -> assertTrue(out.contains("<skill name=\"alpha\">\n# Skill: alpha\n\nDo alpha\n")),
        () -> assertFalse(out.contains("[…truncated]")),
        () ->
            assertEquals(
                1.0, meters.find("router.skills.injected").tag("skill", "alpha").counter().count()),
        () -> assertEquals("alpha", tracer.onlySpan().getTags().get("skill")),
        () ->
            assertTrue(
                logs.list.stream()
                    .anyMatch(
                        e -> e.getFormattedMessage().equals("Skills: injecting [alpha (1.00)]")),
                () -> logs.list.toString()));
  }

  @Test
  @DisplayName("a blank plugins path loads no plugin skills (the plugin list isn't read)")
  void blankPluginsPath() {
    final com.lantz.airouter.plugins.PluginProperties plugins =
        Mockito.mock(com.lantz.airouter.plugins.PluginProperties.class);
    assertTrue(new SkillRegistry("no-skills", " ", plugins, new SkillsConfig()).isEmpty());
    Mockito.verifyNoInteractions(plugins);
  }

  @Test
  @DisplayName("the registry logs how many skills it has and, when any, their names")
  void registryLog() {
    final Logger logger = (Logger) LoggerFactory.getLogger(SkillRegistry.class);
    final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    logs.start();
    logger.addAppender(logs);
    try {
      new SkillRegistry("no-skills");
      new SkillRegistry("skills-renamed-fixtures");
    } finally {
      logger.detachAppender(logs);
    }
    final List<String> lines = logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    assertTrue(lines.contains("SkillRegistry: 0 skill(s) available"), lines::toString);
    assertTrue(
        lines.contains("SkillRegistry: 1 skill(s) available — renamed-skill"), lines::toString);
  }
}
