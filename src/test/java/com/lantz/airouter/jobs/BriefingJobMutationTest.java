package com.lantz.airouter.jobs;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.lantz.airouter.TestNet.LOOPBACK;
import static com.lantz.airouter.jobs.BriefingSelectorTest.item;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.lantz.airouter.config.LocalConfig;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

@DisplayName("BriefingJob (edges)")
class BriefingJobMutationTest {

  private static WireMockServer ollama;

  @TempDir Path dir;

  private final FeedItems feedItems = mock(FeedItems.class);
  private final EmbeddingModel embeddings = mock(EmbeddingModel.class);
  private final MoreReading moreReading = mock(MoreReading.class);
  private final Mailer mailer = mock(Mailer.class);
  private final LocalConfig localConfig = mock(LocalConfig.class);
  private BriefingProperties props;

  @BeforeAll
  static void start() {
    ollama =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    ollama.start();
  }

  @AfterAll
  static void stop() {
    ollama.stop();
  }

  @BeforeEach
  void setUp() throws Exception {
    ollama.resetAll();
    ollama.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(aResponse().withBody("{\"message\":{\"content\":\"Overview text.\"}}")));
    when(localConfig.getDefaultModelUrl()).thenReturn("http://" + LOOPBACK + ":" + ollama.port());
    when(localConfig.getDefaultModelName()).thenReturn("qwen-fast");
    props = new BriefingProperties();
    props.setOutDir(dir.toString());
    props.setZone("UTC");
    props.setFallbackMinScore(0.5);
    props.setSameStory(0.999);
    props.setTopics(
        List.of(
            new BriefingProperties.Topic("Apple", "Apple news"),
            new BriefingProperties.Topic("Space", "Space news")));
    when(embeddings.embedAll(any()))
        .thenAnswer(
            inv -> {
              final List<TextSegment> segments = inv.getArgument(0);
              if (segments.isEmpty()) throw new IllegalArgumentException("nothing to embed");
              return Response.from(
                  segments.stream()
                      .map(t -> Embedding.from(BriefingJobTest.vector(t.text())))
                      .toList());
            });
    when(feedItems.since(any()))
        .thenReturn(
            List.of(
                item("macrumors", "iPhone", "https://macrumors.com/a", 1),
                item("9to5mac", "Mac", "https://9to5mac.com/b", 2)));
    when(moreReading.find(anyString(), any())).thenReturn(Optional.empty());
    when(mailer.send(anyString(), anyString(), anyString()))
        .thenReturn(new Mailer.Result(Mailer.Outcome.SENT, ""));
  }

  private BriefingJob job() {
    final BriefingJob j =
        new BriefingJob(props, feedItems, embeddings, moreReading, localConfig, 4096);
    j.setMailer(mailer);
    return j;
  }

  private BriefingJob withClassifier(final String answer) {
    ollama.stubFor(
        post(urlEqualTo("/api/chat"))
            .atPriority(1)
            .withRequestBody(containing("You sort news items"))
            .willReturn(aResponse().withBody("{\"message\":{\"content\":\"" + answer + "\"}}")));
    props.setClassifyUrl("http://" + LOOPBACK + ":" + ollama.port());
    props.setClassifyModel("big");
    return job();
  }

  private static String html(final BriefingJob.Run run) throws Exception {
    return Files.readString(Path.of(run.file()));
  }

  @Test
  @DisplayName("one story is 'story', not 'stories'")
  void oneStory() throws Exception {
    when(feedItems.since(any()))
        .thenReturn(List.of(item("macrumors", "iPhone", "https://macrumors.com/a", 1)));
    assertTrue(html(job().run(false)).contains("1 story from 1 feed items since "));
  }

  @Test
  @DisplayName("two stories are 'stories'")
  void twoStories() throws Exception {
    assertTrue(html(job().run(false)).contains("2 stories from 2 feed items since "));
  }

  @Test
  @DisplayName("an item the model sorted keeps its topic while an unsorted one falls back")
  void sortedKeptBesideFallback() throws Exception {
    final String html = html(withClassifier("1: B\\n").run(false));
    assertTrue(html.contains(">Space</h2>"));
    assertTrue(html.contains(">Apple</h2>"));
  }

  @Test
  @DisplayName("no items: nothing is embedded")
  void noItems() throws Exception {
    when(feedItems.since(any())).thenReturn(List.of());
    assertEquals("NOTHING_NEW", job().run(false).mail());
  }

  @Test
  @DisplayName("items the model sorted keep their topic, and no phrase is embedded")
  void sortedKept() throws Exception {
    final String html = html(withClassifier("1: B\\n2: B").run(false));
    assertTrue(html.contains(">Space</h2>"));
    assertFalse(html.contains(">Apple</h2>"));
    verify(embeddings, times(1)).embedAll(any());
  }

  @Test
  @DisplayName("a blank description phrase is left out")
  void blankPhrase() throws Exception {
    props.setTopics(List.of(new BriefingProperties.Topic("Apple", "Apple news; ")));
    when(feedItems.since(any())).thenReturn(List.of(item("bbc", "Weather", "", 1)));
    assertEquals("NOTHING_NEW", job().run(false).mail());
  }

  @Test
  @DisplayName("a phrase exactly at the minimum score counts")
  void exactMinimum() throws Exception {
    props.setFallbackMinScore(1.0);
    when(feedItems.since(any()))
        .thenReturn(List.of(item("macrumors", "iPhone", "https://macrumors.com/a", 1)));
    assertEquals(1, job().run(false).stories());
  }

  @Test
  @DisplayName("an item without a summary is listed without a colon")
  void blankSummary() throws Exception {
    when(feedItems.since(any()))
        .thenReturn(
            List.of(
                new FeedItems.Item(
                    "macrumors", "iPhone", "https://macrumors.com/a", "", Instant.EPOCH)));
    job().run(false);
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(containing("[macrumors] iPhone")));
    ollama.verify(
        0, postRequestedFor(urlEqualTo("/api/chat")).withRequestBody(containing("] iPhone: ")));
  }

  @Test
  @DisplayName("overviews can come from the fast model even with a sorting model")
  void overviewFromFastModel() {
    props.setOverviewWithClassifier(false);
    withClassifier("1: A\\n2: A").run(false);
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(containing("\"model\":\"qwen-fast\""))
            .withRequestBody(containing("overview of one topic")));
    ollama.verify(
        0,
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(containing("\"model\":\"big\""))
            .withRequestBody(containing("overview of one topic")));
  }

  @Test
  @DisplayName("without a sorting model the overview still comes from the fast model")
  void overviewWithoutClassifier() throws Exception {
    props.setOverviewWithClassifier(true);
    assertTrue(html(job().run(false)).contains("Overview text."));
  }

  @Test
  @DisplayName("an overview of exactly 900 characters is kept whole")
  void tidyExact() {
    assertEquals("x".repeat(900), BriefingJob.tidy("x".repeat(900)));
  }

  @Test
  @DisplayName("more reading skips the hosts of every item in the story")
  @SuppressWarnings("unchecked")
  void moreReadingHosts() throws Exception {
    when(feedItems.since(any()))
        .thenReturn(
            List.of(
                item("macrumors", "iPhone", "https://macrumors.com/a", 1),
                item("9to5mac", "iPhone deal", "https://9to5mac.com/b", 2)));
    job().run(false);
    final ArgumentCaptor<Set<String>> hosts = ArgumentCaptor.forClass(Set.class);
    verify(moreReading).find(anyString(), hosts.capture());
    assertEquals(Set.of("macrumors.com", "9to5mac.com"), hosts.getValue());
  }

  @Test
  @DisplayName("the saved file is named in the configured zone")
  void zone() {
    final Instant now = Instant.now();
    final ZoneId system = ZoneId.systemDefault();
    final String zone =
        system.getRules().getOffset(now).getTotalSeconds() == 14 * 3600
            ? "UTC"
            : "Pacific/Kiritimati";
    props.setZone(zone);
    final BriefingJob.Run run = job().run(false);
    assertEquals(
        "briefing-"
            + DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                .format(run.startedAt().atZone(ZoneId.of(zone)))
            + ".html",
        Path.of(run.file()).getFileName().toString());
  }

  @Test
  @DisplayName("a run's seconds count the time it took")
  void seconds() throws Exception {
    when(feedItems.since(any()))
        .thenAnswer(
            i -> {
              Thread.sleep(1_050);
              return List.of();
            });
    assertTrue(job().run(false).seconds() >= 1);
  }
}
