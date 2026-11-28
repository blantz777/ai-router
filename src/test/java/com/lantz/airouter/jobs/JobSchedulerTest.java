package com.lantz.airouter.jobs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lantz.airouter.jobs.JobSpec.IssueRef;
import java.io.IOException;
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

@DisplayName("JobScheduler")
class JobSchedulerTest {

  private static final IssueRef ISSUE = new IssueRef("ai", "Ai-router", 4);

  @TempDir Path dir;
  private final TaskScheduler tasks = mock(TaskScheduler.class);
  private final ScheduledFuture<?> future = mock(ScheduledFuture.class);
  private final BriefingJob briefing = mock(BriefingJob.class);
  private final PromptJobRunner prompts = mock(PromptJobRunner.class);
  private final IssueClient issues = mock(IssueClient.class);
  private final JobsProperties props = new JobsProperties();
  private Path jobsFile;
  private JobScheduler scheduler;

  @BeforeEach
  @SuppressWarnings({"unchecked", "rawtypes"})
  void setUp() throws Exception {
    jobsFile = dir.resolve("jobs.yaml");
    props.setFile(jobsFile.toString());
    props.setDir(dir.resolve("runs").toString());
    props.setZone("UTC");
    Files.writeString(
        jobsFile,
        """
        jobs:
          - name: plain
            schedule: "0 0 9 * * *"
            prompt: p
          - name: watch
            schedule: "0 0 9 * * MON"
            issue: ai/Ai-router#4
            attention: "yes"
            prompt: p
          - name: paused
            enabled: false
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

  @Test
  @DisplayName("reload schedules the enabled jobs; status shows next runs and the issue")
  void reload() {
    assertEquals(List.of(), scheduler.reload());
    assertEquals(
        List.of("plain", "watch", "briefing"),
        scheduler.scheduledNames().stream().sorted((a, b) -> order(a) - order(b)).toList());
    final List<JobScheduler.Status> status = scheduler.status();
    assertEquals(4, status.size());
    assertNotNull(status.get(0).next());
    assertNull(status.get(2).next());
    assertEquals("ai/Ai-router#4", status.get(1).issue());
    assertEquals("prompt", status.get(0).kind());
    assertTrue(scheduler.job("paused").isPresent());

    props.setEnabled(false);
    scheduler.reload();
    assertEquals(List.of(), scheduler.scheduledNames());
    assertNull(scheduler.status().get(0).next());
    verify(future, times(3)).cancel(false);
  }

  private static int order(final String name) {
    return List.of("plain", "watch", "briefing").indexOf(name);
  }

  @Test
  @DisplayName("a job whose tools fail the check, or an unreadable file, is reported")
  void problems() throws Exception {
    when(prompts.check(any()))
        .thenAnswer(
            i -> ((JobSpec) i.getArgument(0)).name().equals("plain") ? "plain: bad tool" : null);
    assertEquals(List.of("plain: bad tool"), scheduler.reload());
    assertTrue(scheduler.job("plain").isEmpty());
    assertEquals(List.of("plain: bad tool"), scheduler.errors());

    Files.writeString(jobsFile, "jobs: [unclosed");
    assertEquals(1, scheduler.reload().size());
    assertEquals(List.of(), scheduler.status());
  }

  @Test
  @DisplayName("a prompt job's run is recorded with its RESULT, newest first, keep trims")
  void runPlain() throws Exception {
    scheduler.reload();
    when(prompts.run(any())).thenReturn("RESULT: no\nnot yet", "first line\nmore");
    props.setKeep(1);
    final JobScheduler.Run run = scheduler.run("plain", "test").orElseThrow();
    assertEquals("OK", run.outcome());
    assertEquals("no", run.result());
    assertFalse(run.commented());
    scheduler.run("plain", "test");
    final List<JobScheduler.Run> history = scheduler.history("plain", 10);
    assertEquals(1, history.size());
    assertEquals("first line", history.get(0).result());
    assertEquals("first line", scheduler.status().get(0).last().result());
    assertTrue(scheduler.run("missing", "test").isEmpty());
    assertEquals(List.of(), scheduler.history("none", 5));
  }

  @Test
  @DisplayName("an issue job comments when the result changes, labels on attention")
  void issueJob() throws Exception {
    scheduler.reload();
    when(issues.state(ISSUE)).thenReturn(IssueClient.State.OPEN);
    when(prompts.run(any())).thenReturn("RESULT: no\nA", "RESULT: No\nB", "**RESULT:** yes\nC");
    assertTrue(scheduler.run("watch", "t").orElseThrow().commented());
    assertFalse(scheduler.run("watch", "t").orElseThrow().commented());
    assertTrue(scheduler.run("watch", "t").orElseThrow().commented());
    verify(issues, times(2)).comment(eq(ISSUE), anyString());
    verify(issues).addLabel(ISSUE, "needs-you");
  }

  @Test
  @DisplayName("comment: always comments every run, never not at all")
  void commentModes() throws Exception {
    Files.writeString(
        jobsFile,
        """
        jobs:
          - name: a
            schedule: "0 0 9 * * *"
            issue: ai/Ai-router#4
            comment: always
            prompt: p
          - name: n
            schedule: "0 0 9 * * *"
            issue: ai/Ai-router#4
            comment: never
            prompt: p
        """);
    scheduler.reload();
    when(issues.state(ISSUE)).thenReturn(IssueClient.State.OPEN);
    when(prompts.run(any())).thenReturn("RESULT: no");
    scheduler.run("a", "t");
    scheduler.run("a", "t");
    scheduler.run("n", "t");
    verify(issues, times(2)).comment(eq(ISSUE), anyString());
  }

  @Test
  @DisplayName("a closed issue retires the job from the file and the schedule")
  void retire() throws Exception {
    scheduler.reload();
    when(issues.state(ISSUE)).thenReturn(IssueClient.State.CLOSED);
    final JobScheduler.Run run = scheduler.run("watch", "t").orElseThrow();
    assertEquals("RETIRED", run.outcome());
    assertTrue(scheduler.job("watch").isEmpty());
    assertFalse(scheduler.scheduledNames().contains("watch"));
    assertFalse(Files.readString(jobsFile).contains("watch"));
    assertTrue(
        Files.readString(dir.resolve("jobs-retired.yaml")).contains("ai/Ai-router#4 was closed"));
    verify(prompts, never()).run(any());
    verify(future).cancel(false);
    assertEquals("RETIRED", scheduler.history("watch", 1).get(0).outcome());
  }

  @Test
  @DisplayName("retiring a job already gone from the file still drops it")
  void retireMissing() throws Exception {
    scheduler.reload();
    Files.writeString(jobsFile, "jobs: []\n");
    when(issues.state(ISSUE)).thenReturn(IssueClient.State.CLOSED);
    assertEquals("RETIRED", scheduler.run("watch", "t").orElseThrow().outcome());
    assertTrue(scheduler.job("watch").isEmpty());
  }

  @Test
  @DisplayName("Forgejo unreachable skips the run; a failed comment is only logged")
  void forgejoDown() throws Exception {
    scheduler.reload();
    when(issues.state(ISSUE)).thenThrow(new IOException("down")).thenReturn(IssueClient.State.OPEN);
    assertEquals("SKIPPED", scheduler.run("watch", "t").orElseThrow().outcome());
    verify(prompts, never()).run(any());
    when(prompts.run(any())).thenReturn("RESULT: yes");
    doThrow(new IOException("403")).when(issues).comment(any(), anyString());
    final JobScheduler.Run run = scheduler.run("watch", "t").orElseThrow();
    assertEquals("OK", run.outcome());
    assertFalse(run.commented());
  }

  @Test
  @DisplayName("the briefing kind builds and mails the briefing; a failed one is FAILED")
  void briefingKind() {
    scheduler.reload();
    when(briefing.run(true))
        .thenReturn(
            new BriefingJob.Run(Instant.EPOCH, Instant.EPOCH, 40, 12, 5, "f", "SENT", "", 9),
            new BriefingJob.Run(Instant.EPOCH, Instant.EPOCH, 0, 0, 0, "", "FAILED", "boom", 1));
    final JobScheduler.Run ok = scheduler.run("briefing", "t").orElseThrow();
    assertEquals("OK", ok.outcome());
    assertEquals("12 stories in 5 topics from 40 feed items; mail SENT", ok.answer());
    final JobScheduler.Run failed = scheduler.run("briefing", "t").orElseThrow();
    assertEquals("FAILED", failed.outcome());
    assertTrue(failed.answer().contains("(boom)"));
  }

  @Test
  @DisplayName("an exception or an interrupt in a run is FAILED")
  void failures() throws Exception {
    scheduler.reload();
    when(prompts.run(any()))
        .thenThrow(new IllegalStateException("bad"))
        .thenThrow(new InterruptedException());
    assertEquals("FAILED", scheduler.run("plain", "t").orElseThrow().outcome());
    final JobScheduler.Run run = scheduler.run("plain", "t").orElseThrow();
    assertEquals("interrupted", run.answer());
    assertTrue(Thread.interrupted());
  }

  @Test
  @DisplayName("start runs a catch-up job once when its time passed; not one that never ran")
  void catchUp() throws Exception {
    final Path runs = dir.resolve("runs");
    Files.createDirectories(runs);
    doAnswer(i -> null).when(tasks).schedule(any(Runnable.class), any(Instant.class));
    scheduler.start();
    verify(tasks, never()).schedule(any(Runnable.class), any(Instant.class));

    Files.writeString(
        runs.resolve(JobScheduler.STATE_FILE),
        "{\"briefing\":{\"lastRun\":\"2020-01-01T00:00:00Z\"},\"x\":1}");
    scheduler.start();
    verify(tasks).schedule(any(Runnable.class), any(Instant.class));

    Files.writeString(
        runs.resolve(JobScheduler.STATE_FILE),
        "{\"briefing\":{\"lastRun\":\"" + Instant.now() + "\"}}");
    scheduler.start();
    verify(tasks).schedule(any(Runnable.class), any(Instant.class));

    Files.writeString(runs.resolve(JobScheduler.STATE_FILE), "not json");
    scheduler.start();
    verify(tasks).schedule(any(Runnable.class), any(Instant.class));
  }

  @Test
  @DisplayName("an unreadable history line is logged, and stop cancels every schedule")
  void historyAndStop() throws Exception {
    scheduler.reload();
    Files.createDirectories(dir.resolve("runs"));
    Files.writeString(dir.resolve("runs/plain.jsonl"), "{broken\n");
    assertEquals(List.of(), scheduler.history("plain", 5));
    scheduler.stop();
    assertEquals(List.of(), scheduler.scheduledNames());
  }

  @Test
  @DisplayName("a run that can't be recorded is still returned")
  void unrecordable() throws Exception {
    scheduler.reload();
    Files.writeString(dir.resolve("runs"), "a file, not a folder");
    when(prompts.run(any())).thenReturn("RESULT: no");
    assertEquals("OK", scheduler.run("plain", "t").orElseThrow().outcome());
  }

  @Test
  @DisplayName("result: the RESULT line in any emphasis, else the first line, at most 120 chars")
  void result() {
    assertEquals("yes", JobScheduler.result("Some intro\n**RESULT:** yes\nmore"));
    assertEquals("unclear", JobScheduler.result("RESULT: **unclear**"));
    assertEquals("first", JobScheduler.result("\n\nfirst\nsecond"));
    assertEquals(120, JobScheduler.result("x".repeat(200)).length());
    assertEquals("", JobScheduler.result(""));
  }

  @Test
  @DisplayName("the comment names the job and says how it ends")
  void commentText() {
    scheduler.reload();
    final String text =
        JobScheduler.commentText(scheduler.job("watch").orElseThrow(), " RESULT: no ");
    assertTrue(text.startsWith("**Scheduled check `watch`**"));
    assertTrue(text.contains("RESULT: no\n\n_From the router's job `watch`"));
    assertTrue(text.contains("stops when this issue is closed"));
  }

  @Test
  @DisplayName("a long answer is cut when stored")
  void longAnswer() throws Exception {
    scheduler.reload();
    when(prompts.run(any())).thenReturn("y".repeat(JobScheduler.MAX_STORED_ANSWER + 10));
    assertTrue(scheduler.run("plain", "t").orElseThrow().answer().endsWith("[cut]"));
  }
}
