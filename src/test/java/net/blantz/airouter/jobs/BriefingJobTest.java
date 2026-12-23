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
package net.blantz.airouter.jobs;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static net.blantz.airouter.TestNet.LOOPBACK;
import static net.blantz.airouter.jobs.BriefingSelectorTest.item;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import net.blantz.airouter.config.LocalConfig;
import net.blantz.airouter.config.LogCapture;
import net.blantz.airouter.gate.NodeGates;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@DisplayName("BriefingJob")
class BriefingJobTest {

  private static WireMockServer ollama;

  @TempDir Path dir;

  /** Embeds by keyword ({@link #vector}), counting the batches it is asked for. */
  private static final class WordEmbeddings implements EmbeddingModel {
    private int batches;

    @Override
    public Response<List<Embedding>> embedAll(final List<TextSegment> segments) {
      batches++;
      // Like the real model, it has no answer for an empty batch.
      if (segments.isEmpty()) throw new IllegalArgumentException("nothing to embed");
      return Response.from(segments.stream().map(t -> Embedding.from(vector(t.text()))).toList());
    }
  }

  /** A web search that always finds the same page, and keeps the hosts it was told to skip. */
  private static final class WikiSearch extends MoreReading {
    private final List<Set<String>> skipped = new ArrayList<>();

    WikiSearch() {
      super("");
    }

    @Override
    public Optional<Link> find(final String query, final Set<String> skipHosts) {
      skipped.add(skipHosts);
      return Optional.of(new Link("Wiki", "https://wiki.org/x"));
    }
  }

  /** A mailer that counts what it is given and answers as told. */
  private static final class Outbox extends Mailer {
    private Mailer.Result answer = new Mailer.Result(Mailer.Outcome.SENT, "");
    private int sent;

    Outbox() {
      super(Path.of("unused"));
    }

    @Override
    Result send(final String subject, final String text, final String html) {
      sent++;
      return answer;
    }
  }

  private final FeedItems feedItems = mock(FeedItems.class);
  private final WordEmbeddings embeddings = new WordEmbeddings();
  private final WikiSearch moreReading = new WikiSearch();
  private final Outbox mailer = new Outbox();
  private final LocalConfig localConfig = mock(LocalConfig.class);
  private BriefingProperties props;
  private BriefingJob job;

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
            .willReturn(
                aResponse().withBody("{\"message\":{\"content\":\"**Overview:** Apple news.\"}}")));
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
    when(feedItems.since(any()))
        .thenReturn(
            List.of(
                item("macrumors", "iPhone", "https://macrumors.com/a", 1),
                item("9to5mac", "Mac", "https://9to5mac.com/b", 2)));
    job = new BriefingJob(props, feedItems, embeddings, moreReading, localConfig, 4096);
    job.setMailer(mailer);
  }

  /** Apple words point one way, space words another, anything else away from both. */
  static float[] vector(final String text) {
    if (text.contains("iPhone") || text.contains("Apple")) return new float[] {1, 0, 0};
    if (text.contains("Mac")) return new float[] {0.9f, 0.43f, 0};
    if (text.contains("Mars") || text.contains("Space")) return new float[] {0, 1, 0};
    return new float[] {0, 0, 1};
  }

  private void classifierAnswers(final String answer) {
    ollama.stubFor(
        post(urlEqualTo("/api/chat"))
            .atPriority(1)
            .withRequestBody(containing("You sort news items"))
            .willReturn(aResponse().withBody("{\"message\":{\"content\":\"" + answer + "\"}}")));
  }

  private static String html(final BriefingJob.Run run) throws Exception {
    return Files.readString(Path.of(run.file()));
  }

  private BriefingJob withClassifier() {
    props.setClassifyUrl("http://" + LOOPBACK + ":" + ollama.port());
    props.setClassifyModel("big");
    final BriefingJob j =
        new BriefingJob(props, feedItems, embeddings, moreReading, localConfig, 4096);
    j.setMailer(mailer);
    return j;
  }

  @Test
  @DisplayName("the model sorts the items; one it leaves out falls back to the phrases")
  void classifier() throws Exception {
    classifierAnswers("1: B\\n");
    final BriefingJob.Run run = withClassifier().run(false);
    assertEquals(2, run.stories());
    // The iPhone item stays where the model put it, though its words are closest to Apple; the
    // Mac item, which the model left out, goes to the topic its words are closest to.
    final String html = html(run);
    assertTrue(html.contains(">Space</h2>"));
    assertTrue(html.contains(">Apple</h2>"));
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(containing("\"model\":\"big\""))
            .withRequestBody(containing("2. [9to5mac] Mac")));
    // The overview came from the sorting model too.
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(containing("\"model\":\"big\""))
            .withRequestBody(containing("overview of one topic")));
    classifierAnswers("1: -\\n2: -");
    assertEquals("NOTHING_NEW", withClassifier().run(false).mail());
    final NodeGates gates = mock(NodeGates.class);
    when(gates.acquire(anyString(), anyString(), any())).thenThrow(new InterruptedException("x"));
    final BriefingJob stopped = withClassifier();
    stopped.setNodeGates(gates);
    stopped.run(false);
    assertTrue(Thread.interrupted());
  }

  @Test
  @DisplayName("builds, saves and mails it; the next run starts from the one sent")
  void runAndSend() throws Exception {
    assertNull(job.last());
    final BriefingJob.Run run = job.run(true);
    assertEquals("SENT", run.mail());
    assertEquals(2, run.items());
    assertEquals(2, run.stories());
    assertEquals(1, run.topics());
    final String html = html(run);
    // With no sorting model set, the overview is the fast model's.
    assertTrue(html.contains("Apple news.") && !html.contains("Overview:"));
    assertTrue(html.contains("2 stories from 2 feed items since "));
    assertTrue(html.contains("More reading: <a href=\"https://wiki.org/x\""));
    assertTrue(html.contains("Morning briefing, "));
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(containing("\"model\":\"qwen-fast\""))
            .withRequestBody(containing("[macrumors] iPhone: sum iPhone")));
    assertEquals(1, mailer.sent);
    assertEquals(run, job.last());
    assertEquals(Optional.of(html), job.latest());
    final Instant sent =
        Instant.parse(Files.readString(dir.resolve(BriefingJob.LAST_SENT)).strip());
    assertEquals(run.startedAt(), sent);
    assertEquals(sent, job.since(Instant.now()));
  }

  @Test
  @DisplayName("not mailed, not configured or failed: saved, and the since mark stays")
  void notSent() throws Exception {
    assertEquals("NOT_ASKED", job.run(false).mail());
    mailer.answer = new Mailer.Result(Mailer.Outcome.FAILED, "refused");
    final BriefingJob.Run failed = job.run(true);
    assertEquals("FAILED", failed.mail());
    assertEquals("refused", failed.detail());
    assertFalse(Files.exists(dir.resolve(BriefingJob.LAST_SENT)));
  }

  @Test
  @DisplayName("nothing on a topic: nothing saved or sent")
  void nothingNew() throws Exception {
    when(feedItems.since(any())).thenReturn(List.of(item("bbc", "Weather", "", 1)));
    final BriefingJob.Run run = job.run(true);
    assertEquals("NOTHING_NEW", run.mail());
    assertEquals("", run.file());
    assertEquals(0, mailer.sent);
    assertEquals(Optional.empty(), job.latest());
  }

  @Test
  @DisplayName("no items at all: nothing new, and the embedding model is not asked")
  void withNoItemsNothingIsEmbedded() throws Exception {
    when(feedItems.since(any())).thenReturn(List.of());
    assertEquals("NOTHING_NEW", job.run(false).mail());
    assertEquals(0, embeddings.batches);
  }

  @Test
  @DisplayName("one story is counted in the singular")
  void aSingleStoryIsCountedInTheSingular() throws Exception {
    when(feedItems.since(any()))
        .thenReturn(List.of(item("macrumors", "iPhone", "https://macrumors.com/a", 1)));
    assertTrue(html(job.run(false)).contains("1 story from 1 feed items since "));
  }

  @Test
  @DisplayName("when the model sorted every item, each keeps its topic and no phrase is embedded")
  void itemsTheModelSortedKeepTheirTopicAndNoPhraseIsEmbedded() throws Exception {
    classifierAnswers("1: B\\n2: B");
    final String html = html(withClassifier().run(false));
    assertTrue(html.contains(">Space</h2>"));
    assertFalse(html.contains(">Apple</h2>"));
    // The one batch is the items themselves.
    assertEquals(1, embeddings.batches);
  }

  @Test
  @DisplayName("a blank phrase in a topic's description matches nothing")
  void aBlankPhraseInADescriptionMatchesNothing() throws Exception {
    // Embedded, the empty phrase after the semicolon would sit right beside an off-topic item.
    props.setTopics(List.of(new BriefingProperties.Topic("Apple", "Apple news; ")));
    when(feedItems.since(any())).thenReturn(List.of(item("bbc", "Weather", "", 1)));
    assertEquals("NOTHING_NEW", job.run(false).mail());
  }

  @Test
  @DisplayName("an item exactly as close to a phrase as the minimum score gets its topic")
  void anItemExactlyAtTheMinimumScoreGetsTheTopic() throws Exception {
    props.setFallbackMinScore(1.0);
    when(feedItems.since(any()))
        .thenReturn(List.of(item("macrumors", "iPhone", "https://macrumors.com/a", 1)));
    assertEquals(1, job.run(false).stories());
  }

  @Test
  @DisplayName("an item without a summary is given to the overview model without a colon")
  void anItemWithoutASummaryIsListedWithoutAColon() throws Exception {
    when(feedItems.since(any()))
        .thenReturn(
            List.of(
                new FeedItems.Item(
                    "macrumors", "iPhone", "https://macrumors.com/a", "", Instant.EPOCH)));
    job.run(false);
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(containing("[macrumors] iPhone")));
    ollama.verify(
        0, postRequestedFor(urlEqualTo("/api/chat")).withRequestBody(containing("] iPhone: ")));
  }

  @Test
  @DisplayName("overviews can be left to the fast model even when a sorting model is set")
  void overviewsCanBeLeftToTheFastModel() {
    props.setOverviewWithClassifier(false);
    classifierAnswers("1: A\\n2: A");
    withClassifier().run(false);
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
  @DisplayName("more reading is looked for away from the site of every item in the story")
  void moreReadingSkipsTheHostsOfEveryItemInTheStory() throws Exception {
    when(feedItems.since(any()))
        .thenReturn(
            List.of(
                item("macrumors", "iPhone", "https://macrumors.com/a", 1),
                item("9to5mac", "iPhone deal", "https://9to5mac.com/b", 2)));
    job.run(false);
    assertEquals(List.of(Set.of("macrumors.com", "9to5mac.com")), moreReading.skipped);
  }

  @Test
  @DisplayName("the saved file is named for the start time in the configured zone")
  void theSavedFileIsNamedInTheConfiguredZone() {
    // A zone whose clock never reads the same as this machine's, so a file named in the system
    // zone can't pass.
    final ZoneId system = ZoneId.systemDefault();
    final String zone =
        system.getRules().getOffset(Instant.now()).getTotalSeconds() == 14 * 3600
            ? "UTC"
            : "Pacific/Kiritimati";
    props.setZone(zone);
    final BriefingJob.Run run = job.run(false);
    assertEquals(
        "briefing-"
            + DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                .format(run.startedAt().atZone(ZoneId.of(zone)))
            + ".html",
        Path.of(run.file()).getFileName().toString());
  }

  @Test
  @DisplayName("a run's seconds count the time it took")
  void aRunsSecondsCountTheTimeItTook() throws Exception {
    when(feedItems.since(any()))
        .thenAnswer(
            i -> {
              Thread.sleep(1_050);
              return List.of();
            });
    assertTrue(job.run(false).seconds() >= 1);
  }

  @Test
  @DisplayName("a failure is recorded; an interrupt is kept")
  void failures() throws Exception {
    org.mockito.Mockito.doThrow(new IllegalStateException("qdrant down"))
        .when(feedItems)
        .since(any());
    final BriefingJob.Run run = job.run(true);
    assertEquals("FAILED", run.mail());
    assertTrue(run.detail().contains("qdrant down"));

    org.mockito.Mockito.doThrow(new InterruptedException("stop")).when(feedItems).since(any());
    assertEquals("FAILED", job.run(true).mail());
    assertTrue(Thread.interrupted());
  }

  @Test
  @DisplayName("overviews and more reading can be off, or fail, and the briefing still goes")
  void optionalParts() throws Exception {
    props.setOverview(false);
    props.setMoreReading(false);
    String html = Files.readString(Path.of(job.run(false).file()));
    assertFalse(html.contains("More reading"));
    ollama.verify(0, postRequestedFor(urlEqualTo("/api/chat")));

    props.setOverview(true);
    ollama.stubFor(post(urlEqualTo("/api/chat")).willReturn(aResponse().withStatus(500)));
    html = Files.readString(Path.of(job.run(false).file()));
    assertTrue(html.contains("iPhone"));

    final NodeGates gates = mock(NodeGates.class);
    when(gates.acquire(anyString(), anyString(), any())).thenThrow(new InterruptedException("x"));
    job.setNodeGates(gates);
    assertEquals("NOT_ASKED", job.run(false).mail());
    assertTrue(Thread.interrupted());
  }

  @Test
  @DisplayName("since: the first lookback, the last sent, at most the max lookback")
  void since() throws Exception {
    final Instant now = Instant.parse("2026-11-23T12:00:00Z");
    assertEquals(now.minus(Duration.ofHours(24)), job.since(now));
    Files.writeString(dir.resolve(BriefingJob.LAST_SENT), "2026-11-23T07:30:00Z\n");
    assertEquals(Instant.parse("2026-11-23T07:30:00Z"), job.since(now));
    Files.writeString(dir.resolve(BriefingJob.LAST_SENT), "2026-10-01T07:30:00Z\n");
    assertEquals(now.minus(Duration.ofDays(3)), job.since(now));
    Files.writeString(dir.resolve(BriefingJob.LAST_SENT), "not a time\n");
    assertEquals(now.minus(Duration.ofHours(24)), job.since(now));
  }

  @Test
  @DisplayName("keeps the newest briefings")
  void keepAndSchedule() throws Exception {
    props.setKeep(1);
    Files.writeString(dir.resolve("briefing-20200101-000000.html"), "old");
    Files.writeString(dir.resolve("other.txt"), "x");
    job.run(false);
    assertEquals(1, job.saved().size());
    assertTrue(Files.exists(dir.resolve("other.txt")));

    props.setZone("");
    job.run(true);
    assertEquals(1, mailer.sent);

    props.setOutDir(dir.resolve("missing").toString());
    assertEquals(List.of(), job.saved());
  }

  @Test
  @DisplayName("tidy: one paragraph, no emphasis or label, capped")
  void tidy() {
    assertEquals("Hi there.", BriefingJob.tidy("Summary:  **Hi**\n there."));
    assertEquals("x".repeat(900), BriefingJob.tidy("x".repeat(900)));
    assertEquals("x".repeat(900) + " …", BriefingJob.tidy("x".repeat(901)));
    assertEquals(902, BriefingJob.tidy("x".repeat(1000)).length());
  }

  @Test
  @DisplayName("a run is logged with its counts, and with its detail only when it has one")
  void aRunIsLoggedWithItsDetailOnlyWhenItHasOne() throws Exception {
    try (LogCapture log = new LogCapture(BriefingJob.class)) {
      job.run(false);
      mailer.answer = new Mailer.Result(Mailer.Outcome.FAILED, "refused");
      job.run(true);
      assertEquals(2, log.lines().size());
      assertTrue(
          log.lines().get(0).endsWith("2 stories in 1 topics, mail NOT_ASKED"), log.lines().get(0));
      assertTrue(
          log.lines().get(1).endsWith("2 stories in 1 topics, mail FAILED (refused)"),
          log.lines().get(1));
    }
  }

  @Test
  @DisplayName(
      "with no sorting model nothing is sent to sort, and no sent mark is not a read failure")
  void withNoSortingModelAndNoSentMarkNothingIsLogged() throws Exception {
    try (LogCapture sorting = new LogCapture(TopicClassifier.class);
        LogCapture briefing = new LogCapture(BriefingJob.class)) {
      assertEquals(2, job.run(false).items());
      assertEquals(List.of(), sorting.lines());
      assertTrue(
          briefing.lines().stream().noneMatch(l -> l.contains("can't read")),
          briefing.lines().toString());
    }
  }
}
