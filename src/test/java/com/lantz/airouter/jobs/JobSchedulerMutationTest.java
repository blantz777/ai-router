package com.lantz.airouter.jobs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lantz.airouter.jobs.JobSpec.IssueRef;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.Trigger;

@DisplayName("JobScheduler (edges)")
class JobSchedulerMutationTest {

  private static final IssueRef ISSUE = new IssueRef("ai", "Ai-router", 4);

  @TempDir Path dir;
  private final TaskScheduler tasks = mock(TaskScheduler.class);
  private final ScheduledFuture<?> future = mock(ScheduledFuture.class);
  private final BriefingJob briefing = mock(BriefingJob.class);
  private final PromptJobRunner prompts = mock(PromptJobRunner.class);
  private final IssueClient issues = mock(IssueClient.class);
  private final JobsProperties props = new JobsProperties();
  private Path jobsFile;
  private Path runs;
  private JobScheduler scheduler;

  @BeforeEach
  @SuppressWarnings({"unchecked", "rawtypes"})
  void setUp() throws Exception {
    jobsFile = dir.resolve("jobs.yaml");
    runs = dir.resolve("runs");
    props.setFile(jobsFile.toString());
    props.setDir(runs.toString());
    props.setZone("UTC");
    write(
        """
        jobs:
          - name: plain
            schedule: "0 0 9 * * *"
            prompt: p
          - name: watch
            schedule: "0 0 9 * * MON"
            issue: ai/Ai-router#4
            prompt: p
          - name: paused
            enabled: false
            catch-up: true
            schedule: "0 0 9 * * *"
            prompt: p
          - name: briefing
            kind: briefing
            schedule: "0 0 8 * * *"
            catch-up: true
        """);
    when(tasks.schedule(any(Runnable.class), any(Trigger.class)))
        .thenReturn((ScheduledFuture) future);
    scheduler = new JobScheduler(props, UnaryOperator.identity(), tasks, briefing, prompts, issues);
  }

  private void write(final String yaml) throws Exception {
    Files.writeString(jobsFile, yaml);
  }

  private void state(final String json) throws Exception {
    Files.createDirectories(runs);
    Files.writeString(runs.resolve(JobScheduler.STATE_FILE), json);
  }

  private JsonNode state() throws Exception {
    return new ObjectMapper().readTree(runs.resolve(JobScheduler.STATE_FILE).toFile());
  }

  @Test
  @DisplayName("catch-up skips a disabled job, a job without catch-up, and all when jobs are off")
  void catchUpOnlyWhenAllowed() throws Exception {
    final String old = "{\"lastRun\":\"2020-01-01T00:00:00Z\"}";
    state("{\"plain\":" + old + ",\"paused\":" + old + "}");
    scheduler.start();
    verify(tasks, never()).schedule(any(Runnable.class), any(Instant.class));

    state("{\"briefing\":" + old + "}");
    props.setEnabled(false);
    scheduler.start();
    verify(tasks, never()).schedule(any(Runnable.class), any(Instant.class));
  }

  @Test
  @DisplayName("a catch-up job whose cron never fires again is not run")
  void catchUpNoNext() throws Exception {
    write(
        """
        jobs:
          - name: never
            kind: briefing
            schedule: "0 0 0 30 2 *"
            catch-up: true
        """);
    state("{\"never\":{\"lastRun\":\"2020-01-01T00:00:00Z\"}}");
    scheduler.start();
    verify(tasks, never()).schedule(any(Runnable.class), any(Instant.class));
  }

  @Test
  @DisplayName("only prompt jobs go through the tool check")
  void checkOnlyPrompts() {
    when(prompts.check(any())).thenReturn("bad");
    scheduler.reload();
    assertTrue(scheduler.job("briefing").isPresent());
    assertTrue(scheduler.job("plain").isEmpty());
  }

  @Test
  @DisplayName("a blank zone uses the system's; a set one is the default for jobs")
  void zones() {
    props.setZone("");
    assertEquals(List.of(), scheduler.reload());
    assertEquals(
        java.time.ZoneId.systemDefault().getId(),
        scheduler.job("plain").orElseThrow().zone().getId());
    props.setZone("Asia/Tokyo");
    scheduler.reload();
    assertEquals("Asia/Tokyo", scheduler.status().get(0).zone());
  }

  @Test
  @DisplayName("a job without an issue never asks Forgejo")
  void noIssue() throws Exception {
    scheduler.reload();
    when(prompts.run(any())).thenReturn("RESULT: x");
    scheduler.run("plain", "t");
    verify(issues, never()).state(any());
  }

  @Test
  @DisplayName("an empty first answer is a change and is commented; no attention, no label")
  void emptyAnswer() throws Exception {
    scheduler.reload();
    when(issues.state(ISSUE)).thenReturn(IssueClient.State.OPEN);
    when(prompts.run(any())).thenReturn("");
    assertTrue(scheduler.run("watch", "t").orElseThrow().commented());
    verify(issues).comment(eq(ISSUE), anyString());
    verify(issues, never()).addLabel(any(), anyString());
    assertEquals("", state().path("watch").path("commented").asText("missing"));
  }

  @Test
  @DisplayName("a state entry that isn't an object is replaced")
  void oddState() throws Exception {
    state("{\"watch\":1,\"plain\":2}");
    scheduler.reload();
    when(issues.state(ISSUE)).thenReturn(IssueClient.State.OPEN);
    when(prompts.run(any())).thenReturn("RESULT: no");
    assertTrue(scheduler.run("watch", "t").orElseThrow().commented());
    assertEquals("OK", scheduler.run("plain", "t").orElseThrow().outcome());
    assertTrue(state().path("plain").has("lastRun"));
    assertEquals("no", state().path("watch").path("commented").asText());
  }

  @Test
  @DisplayName("a state file that isn't an object is started over")
  void arrayState() throws Exception {
    state("[1,2]");
    scheduler.reload();
    when(prompts.run(any())).thenReturn("RESULT: no");
    assertEquals("OK", scheduler.run("plain", "t").orElseThrow().outcome());
    assertTrue(state().path("plain").has("lastRun"));
  }

  @Test
  @DisplayName("a run records lastRun; a skipped one doesn't")
  void lastRun() throws Exception {
    scheduler.reload();
    when(issues.state(ISSUE)).thenThrow(new java.io.IOException("down"));
    assertEquals("SKIPPED", scheduler.run("watch", "t").orElseThrow().outcome());
    assertFalse(Files.exists(runs.resolve(JobScheduler.STATE_FILE)));
    when(prompts.run(any())).thenReturn("RESULT: no");
    final JobScheduler.Run run = scheduler.run("plain", "t").orElseThrow();
    assertEquals(run.startedAt().toString(), state().path("plain").path("lastRun").asText());
  }

  @Test
  @DisplayName("history keeps every run, newest first, up to the limit, skipping blank lines")
  void history() throws Exception {
    scheduler.reload();
    when(prompts.run(any())).thenReturn("one", "two", "three");
    scheduler.run("plain", "t");
    scheduler.run("plain", "t");
    scheduler.run("plain", "t");
    assertEquals(
        List.of("three", "two", "one"),
        scheduler.history("plain", 10).stream().map(JobScheduler.Run::result).toList());
    assertEquals(
        List.of("three", "two"),
        scheduler.history("plain", 2).stream().map(JobScheduler.Run::result).toList());
    final Path p = runs.resolve("plain.jsonl");
    Files.writeString(p, Files.readString(p) + "\n\n");
    assertEquals(1, scheduler.history("plain", 1).size());
    assertEquals(3, scheduler.history("plain", 9).size());
  }

  @Test
  @DisplayName("retiring an unscheduled job works and keeps the other jobs")
  void retireUnscheduled() throws Exception {
    props.setEnabled(false);
    scheduler.reload();
    when(issues.state(ISSUE)).thenReturn(IssueClient.State.CLOSED);
    assertEquals("RETIRED", scheduler.run("watch", "t").orElseThrow().outcome());
    assertEquals(
        List.of("plain", "paused", "briefing"),
        scheduler.status().stream().map(JobScheduler.Status::name).toList());
  }

  @Test
  @DisplayName("a run's seconds count the time it took")
  void seconds() throws Exception {
    scheduler.reload();
    when(prompts.run(any()))
        .thenAnswer(
            i -> {
              Thread.sleep(1_050);
              return "RESULT: ok";
            });
    assertTrue(scheduler.run("plain", "t").orElseThrow().seconds() >= 1);
  }

  @Test
  @DisplayName("an answer of exactly the stored maximum is kept whole")
  void exactMax() throws Exception {
    scheduler.reload();
    final String answer = "y".repeat(JobScheduler.MAX_STORED_ANSWER);
    when(prompts.run(any())).thenReturn(answer);
    assertEquals(answer, scheduler.run("plain", "t").orElseThrow().answer());
  }

  @Test
  @DisplayName("stop cancels the schedules")
  void stop() {
    scheduler.reload();
    scheduler.stop();
    verify(future, org.mockito.Mockito.times(3)).cancel(false);
  }
}
