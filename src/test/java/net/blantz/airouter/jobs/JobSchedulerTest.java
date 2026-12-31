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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.function.UnaryOperator;
import net.blantz.airouter.config.LogCapture;
import net.blantz.airouter.jobs.JobSpec.IssueRef;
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
  private Path runs;
  private JobScheduler scheduler;

  @BeforeEach
  @SuppressWarnings({"unchecked", "rawtypes"})
  void setUp() throws Exception {
    jobsFile = dir.resolve("jobs.yaml");
    props.setFile(jobsFile.toString());
    runs = dir.resolve("runs");
    props.setDir(runs.toString());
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

  /** Puts this in the state file the scheduler reads at startup. */
  private void savedState(final String json) throws Exception {
    Files.createDirectories(runs);
    Files.writeString(runs.resolve(JobScheduler.STATE_FILE), json);
  }

  private JsonNode savedState() throws Exception {
    return new ObjectMapper().readTree(runs.resolve(JobScheduler.STATE_FILE).toFile());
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
  @DisplayName("only prompt jobs go through the tool check")
  void onlyPromptJobsGoThroughTheToolCheck() {
    when(prompts.check(any())).thenReturn("bad");
    scheduler.reload();
    assertTrue(scheduler.job("briefing").isPresent());
    assertTrue(scheduler.job("plain").isEmpty());
  }

  @Test
  @DisplayName("a job without a zone runs in the configured zone, or the system's when none is set")
  void aJobWithoutAZoneRunsInTheConfiguredZoneOrTheSystems() {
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
  @DisplayName("a prompt job's run is recorded with its RESULT, newest first, keep trims")
  void runPlain() throws Exception {
    scheduler.reload();
    when(prompts.run(any())).thenReturn("RESULT: no\nnot yet", "first line\nmore");
    props.setKeep(1);
    final JobScheduler.Run run = scheduler.run("plain", "test").orElseThrow();
    assertEquals("OK", run.outcome());
    assertEquals("no", run.result());
    assertFalse(run.commented());
    assertEquals(List.of(), run.cutInputs());
    when(prompts.cutInputs("plain")).thenReturn(List.of("http http://x: 9 characters, cut"));
    scheduler.run("plain", "test");
    final List<JobScheduler.Run> history = scheduler.history("plain", 10);
    assertEquals(1, history.size());
    assertEquals(List.of("http http://x: 9 characters, cut"), history.get(0).cutInputs());
    assertEquals("first line", history.get(0).result());
    assertEquals("first line", scheduler.status().get(0).last().result());
    assertTrue(scheduler.run("missing", "test").isEmpty());
    assertEquals(List.of(), scheduler.history("none", 5));
    // A job tied to no issue has nothing to ask Forgejo.
    verify(issues, never()).state(any());
  }

  @Test
  @DisplayName("a run recorded before inputs were reported reads back with none cut")
  void anOlderRunRecordHasNoCutInputs() throws Exception {
    final JobScheduler.Run old =
        new com.fasterxml.jackson.databind.ObjectMapper()
            .findAndRegisterModules()
            .readValue(
                "{\"job\":\"a\",\"startedAt\":\"2026-12-28T15:00:00Z\",\"seconds\":3,"
                    + "\"outcome\":\"OK\",\"result\":\"no\",\"answer\":\"RESULT: no\","
                    + "\"commented\":false}",
                JobScheduler.Run.class);
    assertEquals(List.of(), old.cutInputs());
    assertEquals("no", old.result());
  }

  @Test
  @DisplayName("history gives every run, newest first, up to the limit, skipping blank lines")
  void historyIsNewestFirstUpToTheLimit() throws Exception {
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
  @DisplayName("a run is remembered as the job's last run; a skipped one is not")
  void aRunIsRememberedAsTheLastRunButASkippedOneIsNot() throws Exception {
    // Catch-up at the next start goes by this time, and a skipped run did nothing to catch up on.
    scheduler.reload();
    when(issues.state(ISSUE)).thenThrow(new IOException("down"));
    assertEquals("SKIPPED", scheduler.run("watch", "t").orElseThrow().outcome());
    assertFalse(Files.exists(runs.resolve(JobScheduler.STATE_FILE)));
    when(prompts.run(any())).thenReturn("RESULT: no");
    final JobScheduler.Run run = scheduler.run("plain", "t").orElseThrow();
    assertEquals(run.startedAt().toString(), savedState().path("plain").path("lastRun").asText());
  }

  @Test
  @DisplayName("a state file that isn't an object is started over")
  void aStateFileThatIsNotAnObjectIsStartedOver() throws Exception {
    savedState("[1,2]");
    scheduler.reload();
    when(prompts.run(any())).thenReturn("RESULT: no");
    assertEquals("OK", scheduler.run("plain", "t").orElseThrow().outcome());
    assertTrue(savedState().path("plain").has("lastRun"));
  }

  @Test
  @DisplayName("a job's state that isn't an object is replaced")
  void aJobsStateThatIsNotAnObjectIsReplaced() throws Exception {
    savedState("{\"watch\":1,\"plain\":2}");
    scheduler.reload();
    when(issues.state(ISSUE)).thenReturn(IssueClient.State.OPEN);
    when(prompts.run(any())).thenReturn("RESULT: no");
    assertTrue(scheduler.run("watch", "t").orElseThrow().commented());
    assertEquals("OK", scheduler.run("plain", "t").orElseThrow().outcome());
    assertTrue(savedState().path("plain").has("lastRun"));
    assertEquals("no", savedState().path("watch").path("commented").asText());
  }

  @Test
  @DisplayName("a run's seconds count the time it took")
  void aRunsSecondsCountTheTimeItTook() throws Exception {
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
  @DisplayName("an empty first answer is a change, so it is commented; it asks for no attention")
  void anEmptyFirstAnswerIsCommentedAndAsksForNoAttention() throws Exception {
    Files.writeString(
        jobsFile,
        """
        jobs:
          - name: watch
            schedule: "0 0 9 * * MON"
            issue: ai/Ai-router#4
            prompt: p
        """);
    scheduler.reload();
    when(issues.state(ISSUE)).thenReturn(IssueClient.State.OPEN);
    when(prompts.run(any())).thenReturn("");
    assertTrue(scheduler.run("watch", "t").orElseThrow().commented());
    verify(issues).comment(eq(ISSUE), anyString());
    // The job names no attention value, and an empty result must not count as matching that.
    verify(issues, never()).addLabel(any(), anyString());
    assertEquals("", savedState().path("watch").path("commented").asText("missing"));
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
  @DisplayName("a job that isn't scheduled is retired all the same, and the other jobs stay")
  void aJobThatIsNotScheduledIsRetiredAndTheOthersStay() throws Exception {
    props.setEnabled(false);
    scheduler.reload();
    when(issues.state(ISSUE)).thenReturn(IssueClient.State.CLOSED);
    assertEquals("RETIRED", scheduler.run("watch", "t").orElseThrow().outcome());
    assertEquals(
        List.of("plain", "paused", "briefing"),
        scheduler.status().stream().map(JobScheduler.Status::name).toList());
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
  @DisplayName("no catch-up for a paused job, a job that didn't ask for it, or with jobs off")
  void noCatchUpForAPausedJobOrOneThatDidNotAskOrWithJobsOff() throws Exception {
    final String old = "{\"lastRun\":\"2020-01-01T00:00:00Z\"}";
    savedState("{\"plain\":" + old + ",\"paused\":" + old + "}");
    scheduler.start();
    verify(tasks, never()).schedule(any(Runnable.class), any(Instant.class));

    savedState("{\"briefing\":" + old + "}");
    props.setEnabled(false);
    scheduler.start();
    verify(tasks, never()).schedule(any(Runnable.class), any(Instant.class));
  }

  @Test
  @DisplayName("no catch-up for a job whose schedule never comes round again")
  void noCatchUpForAJobWhoseScheduleNeverComesRoundAgain() throws Exception {
    Files.writeString(
        jobsFile,
        """
        jobs:
          - name: never
            kind: briefing
            schedule: "0 0 0 30 2 *"
            catch-up: true
        """);
    savedState("{\"never\":{\"lastRun\":\"2020-01-01T00:00:00Z\"}}");
    scheduler.start();
    verify(tasks, never()).schedule(any(Runnable.class), any(Instant.class));
  }

  @Test
  @DisplayName("a history with an unreadable line gives no runs")
  void unreadableHistory() throws Exception {
    scheduler.reload();
    Files.createDirectories(runs);
    Files.writeString(runs.resolve("plain.jsonl"), "{broken\n");
    assertEquals(List.of(), scheduler.history("plain", 5));
  }

  @Test
  @DisplayName("stop cancels every schedule")
  void stopCancelsEverySchedule() {
    scheduler.reload();
    scheduler.stop();
    assertEquals(List.of(), scheduler.scheduledNames());
    verify(future, times(3)).cancel(false);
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
  @DisplayName("an answer is stored whole up to the most kept, and cut past it")
  void anAnswerIsStoredWholeUpToTheMostKeptAndCutPastIt() throws Exception {
    scheduler.reload();
    final String most = "y".repeat(JobScheduler.MAX_STORED_ANSWER);
    when(prompts.run(any())).thenReturn(most, most + "y".repeat(10));
    assertEquals(most, scheduler.run("plain", "t").orElseThrow().answer());
    assertEquals(most + "\n[cut]", scheduler.run("plain", "t").orElseThrow().answer());
  }

  @Test
  @DisplayName("a run is logged with its outcome, and with its result only when it has one")
  void aRunIsLoggedWithItsResultOnlyWhenItHasOne() throws Exception {
    scheduler.reload();
    when(prompts.run(any())).thenReturn("RESULT: no", "");
    try (LogCapture log = new LogCapture(JobScheduler.class)) {
      scheduler.run("plain", "test");
      scheduler.run("plain", "test");
      final List<String> runs =
          log.lines().stream().filter(l -> l.startsWith("Jobs: plain")).toList();
      assertEquals(2, runs.size());
      assertTrue(runs.get(0).matches("Jobs: plain \\(test\\) OK in \\d+ s: no"), runs.get(0));
      assertTrue(runs.get(1).matches("Jobs: plain \\(test\\) OK in \\d+ s"), runs.get(1));
    }
  }

  @Test
  @DisplayName("a retirement is logged, and says so when the job was no longer in the file")
  void aRetirementIsLoggedAndSaysWhenTheJobWasAlreadyGone() throws Exception {
    scheduler.reload();
    when(issues.state(ISSUE)).thenReturn(IssueClient.State.CLOSED);
    try (LogCapture log = new LogCapture(JobScheduler.class)) {
      scheduler.run("watch", "t");
      assertTrue(
          log.lines().contains("Jobs: retired watch (ai/Ai-router#4 closed)"),
          log.lines().toString());
    }
    Files.writeString(
        jobsFile,
        """
        jobs:
          - name: gone
            schedule: "0 0 9 * * *"
            issue: ai/Ai-router#4
            prompt: p
        """);
    scheduler.reload();
    Files.writeString(jobsFile, "jobs: []\n");
    try (LogCapture log = new LogCapture(JobScheduler.class)) {
      scheduler.run("gone", "t");
      assertTrue(
          log.lines()
              .contains("Jobs: retired gone (ai/Ai-router#4 closed); it was no longer in the file"),
          log.lines().toString());
    }
  }

  @Test
  @DisplayName("a job with no history and no state file yet reads nothing and warns of nothing")
  void aMissingHistoryOrStateFileIsNotAReadFailure() throws Exception {
    scheduler.reload();
    when(issues.state(ISSUE)).thenReturn(IssueClient.State.OPEN);
    when(prompts.run(any())).thenReturn("RESULT: no");
    try (LogCapture log = new LogCapture(JobScheduler.class)) {
      assertEquals(List.of(), scheduler.history("watch", 5));
      scheduler.run("watch", "t");
      assertTrue(
          log.lines().stream().noneMatch(l -> l.contains("can't read")), log.lines().toString());
    }
  }
}
