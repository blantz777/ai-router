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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.lantz.airouter.config.LocalConfig;
import com.lantz.airouter.gate.NodeGates;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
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

  private final FeedItems feedItems = mock(FeedItems.class);
  private final EmbeddingModel embeddings = mock(EmbeddingModel.class);
  private final MoreReading moreReading = mock(MoreReading.class);
  private final Mailer mailer = mock(Mailer.class);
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
    when(embeddings.embedAll(any()))
        .thenAnswer(
            inv -> {
              final List<TextSegment> segments = inv.getArgument(0);
              return Response.from(
                  segments.stream().map(t -> Embedding.from(vector(t.text()))).toList());
            });
    when(feedItems.since(any()))
        .thenReturn(
            List.of(
                item("macrumors", "iPhone", "https://macrumors.com/a", 1),
                item("9to5mac", "Mac", "https://9to5mac.com/b", 2)));
    when(moreReading.find(anyString(), any()))
        .thenReturn(Optional.of(new MoreReading.Link("Wiki", "https://wiki.org/x")));
    when(mailer.send(anyString(), anyString(), anyString()))
        .thenReturn(new Mailer.Result(Mailer.Outcome.SENT, ""));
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
    classifierAnswers("1: A\\n");
    final BriefingJob.Run run = withClassifier().run(false);
    assertEquals(2, run.stories());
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
    final String html = Files.readString(Path.of(run.file()));
    assertTrue(html.contains("Apple news.") && !html.contains("Overview:"));
    assertTrue(html.contains("More reading: <a href=\"https://wiki.org/x\""));
    assertTrue(html.contains("Morning briefing, "));
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(containing("[macrumors] iPhone: sum iPhone")));
    verify(mailer).send(anyString(), anyString(), anyString());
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
    when(mailer.send(anyString(), anyString(), anyString()))
        .thenReturn(new Mailer.Result(Mailer.Outcome.FAILED, "refused"));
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
    verify(mailer, never()).send(anyString(), anyString(), anyString());
    assertEquals(Optional.empty(), job.latest());
    when(feedItems.since(any())).thenReturn(List.of());
    assertEquals("NOTHING_NEW", job.run(false).mail());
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
  @DisplayName("keeps the newest briefings, and the schedule obeys enabled")
  void keepAndSchedule() throws Exception {
    props.setKeep(1);
    Files.writeString(dir.resolve("briefing-20200101-000000.html"), "old");
    Files.writeString(dir.resolve("other.txt"), "x");
    job.run(false);
    assertEquals(1, job.saved().size());
    assertTrue(Files.exists(dir.resolve("other.txt")));

    props.setEnabled(false);
    job.scheduled();
    verify(mailer, never()).send(anyString(), anyString(), anyString());
    props.setEnabled(true);
    props.setZone("");
    job.scheduled();
    verify(mailer).send(anyString(), anyString(), anyString());

    props.setOutDir(dir.resolve("missing").toString());
    assertEquals(List.of(), job.saved());
  }

  @Test
  @DisplayName("tidy: one paragraph, no emphasis or label, capped")
  void tidy() {
    assertEquals("Hi there.", BriefingJob.tidy("Summary:  **Hi**\n there."));
    assertEquals(902, BriefingJob.tidy("x".repeat(1000)).length());
  }
}
