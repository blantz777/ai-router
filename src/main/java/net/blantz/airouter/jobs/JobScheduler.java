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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.blantz.airouter.jobs.JobSpec.Comment;
import net.blantz.airouter.jobs.JobSpec.IssueRef;
import net.blantz.airouter.jobs.JobSpec.Kind;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.scheduling.support.CronTrigger;

/**
 * Runs the jobs in {@code jobs.yaml} on their schedules (cluster-build#9).
 *
 * <p>A run of a job tied to an issue first asks Forgejo whether the issue is still open. When it is
 * closed, the job is retired: cut from {@code jobs.yaml} into {@code jobs-retired.yaml} and no
 * longer scheduled, so a closed issue is never checked again. When Forgejo can't be asked, the run
 * is skipped. After a run the job comments its answer on the issue as its {@code comment} setting
 * says; it never closes the issue, and a {@code RESULT:} line equal to its {@code attention} value
 * adds the attention label ({@code needs-you}).
 *
 * <p>Each run is one JSON line in {@code <dir>/<job>.jsonl} (the newest {@code keep}); the last
 * result and the last commented result per job are in {@code <dir>/jobs-state.json}, read at
 * startup. A job with {@code catch-up: true} whose time passed while the router was down runs once
 * at startup.
 */
public class JobScheduler {

  private static final Logger log = LoggerFactory.getLogger(JobScheduler.class);
  private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
  private static final Pattern RESULT =
      Pattern.compile("(?im)^\\s*\\**RESULT\\**\\s*:\\s*\\**\\s*(.+?)\\s*\\**\\s*$");
  static final String STATE_FILE = "jobs-state.json";
  static final int MAX_STORED_ANSWER = 20_000;

  /**
   * One run.
   *
   * @param job the job
   * @param startedAt when it started
   * @param seconds how long it took
   * @param outcome {@code OK}, {@code FAILED}, {@code SKIPPED} or {@code RETIRED}
   * @param result the {@code RESULT:} value, else the answer's first line
   * @param answer the job's output (cut), or why it failed or was skipped
   * @param commented whether it commented on its issue
   * @param cutInputs the inputs that lost content to their limits, one line each (Ai-router#57);
   *     empty when the model saw all of every input
   */
  public record Run(
      String job,
      Instant startedAt,
      long seconds,
      String outcome,
      String result,
      String answer,
      boolean commented,
      List<String> cutInputs) {

    /** A run recorded before inputs were reported has no list. */
    public Run {
      cutInputs = cutInputs == null ? List.of() : List.copyOf(cutInputs);
    }

    /**
     * A run whose inputs were all read whole (or that read none).
     *
     * @param job the job
     * @param startedAt when it started
     * @param seconds how long it took
     * @param outcome how it ended
     * @param result the {@code RESULT:} value
     * @param answer the output
     * @param commented whether it commented
     */
    public Run(
        final String job,
        final Instant startedAt,
        final long seconds,
        final String outcome,
        final String result,
        final String answer,
        final boolean commented) {
      this(job, startedAt, seconds, outcome, result, answer, commented, List.of());
    }
  }

  /**
   * What the API shows of a job.
   *
   * @param name the job
   * @param kind what it runs
   * @param schedule its cron
   * @param zone the cron's zone
   * @param enabled whether it runs on its schedule
   * @param issue the issue it reports to, or {@code null}
   * @param next its next run, or {@code null}
   * @param last its last run, or {@code null}
   */
  public record Status(
      String name,
      String kind,
      String schedule,
      String zone,
      boolean enabled,
      @Nullable String issue,
      @Nullable Instant next,
      @Nullable Run last) {}

  private final JobsProperties props;
  private final JobFile file;
  private final UnaryOperator<String> resolve;
  private final TaskScheduler scheduler;
  private final BriefingJob briefing;
  private final PromptJobRunner prompts;
  private final IssueClient issues;
  private final Map<String, ScheduledFuture<?>> scheduled = new ConcurrentHashMap<>();
  private final Map<String, Object> locks = new ConcurrentHashMap<>();
  private final Object stateLock = new Object();
  private final Object reloadLock = new Object();
  private volatile List<JobSpec> jobs = List.of();
  private volatile List<String> errors = List.of();

  JobScheduler(
      final JobsProperties props,
      final UnaryOperator<String> resolve,
      final TaskScheduler scheduler,
      final BriefingJob briefing,
      final PromptJobRunner prompts,
      final IssueClient issues) {
    this.props = props;
    this.file = new JobFile(Path.of(props.getFile()));
    this.resolve = resolve;
    this.scheduler = scheduler;
    this.briefing = briefing;
    this.prompts = prompts;
    this.issues = issues;
  }

  /** Reads the jobs, schedules them, and runs once each catch-up job that missed its time. */
  public void start() {
    reload();
    for (final JobSpec job : jobs) {
      if (job.enabled() && job.catchUp() && props.isEnabled() && missed(job)) {
        log.info("Jobs: {} missed its time while the router was down; running it now", job.name());
        // Fire-and-forget: a one-off catch-up run, not tracked in the scheduled map.
        final ScheduledFuture<?> unused =
            scheduler.schedule(() -> run(job.name(), "catch-up"), Instant.now());
      }
    }
  }

  /**
   * Reads {@code jobs.yaml} again and reschedules every job.
   *
   * @return the problems found (invalid entries are left out)
   */
  public List<String> reload() {
    synchronized (reloadLock) {
      return reloadLocked();
    }
  }

  private List<String> reloadLocked() {
    scheduled.values().forEach(f -> f.cancel(false));
    scheduled.clear();
    final List<String> problems = new ArrayList<>();
    try {
      final JobFile.Loaded loaded = file.load(resolve, defaultZone());
      problems.addAll(loaded.errors());
      final List<JobSpec> valid = new ArrayList<>();
      for (final JobSpec job : loaded.jobs()) {
        final String problem = job.kind() == Kind.PROMPT ? prompts.check(job) : null;
        if (problem != null) {
          problems.add(problem);
        } else {
          valid.add(job);
        }
      }
      jobs = List.copyOf(valid);
    } catch (IOException | RuntimeException e) {
      problems.add(file.path() + ": " + e.getMessage());
      jobs = List.of();
    }
    errors = List.copyOf(problems);
    problems.forEach(p -> log.warn("Jobs: {}", p));
    if (props.isEnabled()) {
      for (final JobSpec job : jobs) {
        if (job.enabled()) {
          scheduled.put(
              job.name(),
              scheduler.schedule(
                  () -> run(job.name(), "schedule"), new CronTrigger(job.cron(), job.zone())));
        }
      }
    }
    log.info(
        "Jobs: {} job(s) from {}, {} scheduled: {}",
        jobs.size(),
        file.path(),
        scheduled.size(),
        jobs.stream().map(JobSpec::name).toList());
    return errors;
  }

  /**
   * The jobs and their next and last runs.
   *
   * @return one status per job
   */
  public List<Status> status() {
    final List<Status> out = new ArrayList<>();
    for (final JobSpec job : jobs) {
      final ZonedDateTime next =
          job.enabled() && props.isEnabled()
              ? CronExpression.parse(job.cron()).next(ZonedDateTime.now(job.zone()))
              : null;
      out.add(
          new Status(
              job.name(),
              job.kind().name().toLowerCase(Locale.ROOT),
              job.cron(),
              job.zone().getId(),
              job.enabled(),
              job.issue() == null ? null : job.issue().toString(),
              next == null ? null : next.toInstant(),
              history(job.name(), 1).stream().findFirst().orElse(null)));
    }
    return out;
  }

  /**
   * The problems the last reload found.
   *
   * @return one line each
   */
  public List<String> errors() {
    return errors;
  }

  /**
   * A job, by name.
   *
   * @param name the name
   * @return it, if loaded
   */
  public Optional<JobSpec> job(final String name) {
    return jobs.stream().filter(j -> j.name().equals(name)).findFirst();
  }

  /**
   * Runs a job now (one run of a job at a time; a second caller waits).
   *
   * @param name the job
   * @param why what started it, for the log
   * @return the run, or empty when there is no such job
   */
  public Optional<Run> run(final String name, final String why) {
    final Optional<JobSpec> found = job(name);
    if (found.isEmpty()) return Optional.empty();
    final JobSpec job = found.get();
    synchronized (locks.computeIfAbsent(name, n -> new Object())) {
      final Instant start = Instant.now();
      Run run;
      try {
        run = runOnce(job, start);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        run = new Run(name, start, secondsSince(start), "FAILED", "", "interrupted", false);
      } catch (Exception e) {
        run = new Run(name, start, secondsSince(start), "FAILED", "", e.toString(), false);
      }
      record(run);
      log.info(
          "Jobs: {} ({}) {} in {} s{}",
          name,
          why,
          run.outcome(),
          run.seconds(),
          run.result().isEmpty() ? "" : ": " + run.result());
      return Optional.of(run);
    }
  }

  private Run runOnce(final JobSpec job, final Instant start) throws Exception {
    final IssueRef issue = job.issue();
    if (issue != null) {
      final IssueClient.State state;
      try {
        state = issues.state(issue);
      } catch (IOException e) {
        return new Run(
            job.name(),
            start,
            secondsSince(start),
            "SKIPPED",
            "",
            "couldn't read " + issue + " (" + e.getMessage() + ")",
            false);
      }
      if (state == IssueClient.State.CLOSED) {
        retire(job, issue);
        return new Run(
            job.name(),
            start,
            secondsSince(start),
            "RETIRED",
            "",
            issue + " is closed; the job was moved to " + file.retiredPath().getFileName(),
            false);
      }
    }
    final String answer;
    List<String> cutInputs = List.of();
    if (job.kind() == Kind.BRIEFING) {
      final BriefingJob.Run b = briefing.run(true);
      answer =
          b.stories()
              + " stories in "
              + b.topics()
              + " topics from "
              + b.items()
              + " feed items; mail "
              + b.mail()
              + (b.detail().isEmpty() ? "" : " (" + b.detail() + ")");
      if ("FAILED".equals(b.mail())) {
        return new Run(job.name(), start, secondsSince(start), "FAILED", "", answer, false);
      }
    } else {
      answer = prompts.run(job);
      cutInputs = prompts.cutInputs(job.name());
    }
    final String result = result(answer);
    final boolean commented = issue != null && comment(job, issue, answer, result);
    return new Run(
        job.name(), start, secondsSince(start), "OK", result, cut(answer), commented, cutInputs);
  }

  private boolean comment(
      final JobSpec job, final IssueRef issue, final String answer, final String result)
      throws InterruptedException {
    final String key = result.toLowerCase(Locale.ROOT);
    final ObjectNode state = state(job.name());
    final boolean changed =
        !state.has("commented") || !key.equals(state.path("commented").asText());
    final boolean post =
        job.comment() == Comment.ALWAYS || job.comment() == Comment.CHANGE && changed;
    boolean done = false;
    try {
      if (post) {
        issues.comment(issue, commentText(job, answer));
        saveState(job.name(), "commented", key);
        done = true;
      }
      if (!job.attention().isBlank() && key.equals(job.attention().toLowerCase(Locale.ROOT))) {
        issues.addLabel(issue, props.getAttentionLabel());
      }
    } catch (IOException e) {
      log.warn("Jobs: {} couldn't update {}: {}", job.name(), issue, e.getMessage());
    }
    return done;
  }

  static String commentText(final JobSpec job, final String answer) {
    return "**Scheduled check `"
        + job.name()
        + "`** ("
        + LocalDate.now(job.zone())
        + ")\n\n"
        + answer.strip()
        + "\n\n_From the router's job `"
        + job.name()
        + "` (`jobs.yaml`, "
        + job.cron()
        + "). It comments when the answer changes and stops when this issue is"
        + " closed._";
  }

  private void retire(final JobSpec job, final IssueRef issue) throws IOException {
    final boolean found =
        file.retire(
            job.name(), "retired " + LocalDate.now(job.zone()) + ": " + issue + " was closed");
    final ScheduledFuture<?> f = scheduled.remove(job.name());
    if (f != null) f.cancel(false);
    final List<JobSpec> kept = new ArrayList<>(jobs);
    kept.removeIf(j -> j.name().equals(job.name()));
    jobs = List.copyOf(kept);
    log.info(
        "Jobs: retired {} ({} closed){}",
        job.name(),
        issue,
        found ? "" : "; it was no longer in the file");
  }

  /**
   * The {@code RESULT:} value of an answer, else its first non-blank line (both at most 120
   * characters).
   *
   * @param answer the answer
   * @return the result
   */
  static String result(final String answer) {
    final Matcher m = RESULT.matcher(answer);
    final String r =
        m.find()
            ? m.group(1)
            : answer.strip().lines().filter(l -> !l.isBlank()).findFirst().orElse("");
    return r.length() <= 120 ? r.strip() : r.substring(0, 120).strip();
  }

  // ── History and state ─────────────────────────────────────────────────────

  /**
   * A job's runs, newest first.
   *
   * @param name the job
   * @param limit at most this many
   * @return the runs
   */
  public List<Run> history(final String name, final int limit) {
    final Path p = dir().resolve(name + ".jsonl");
    if (!Files.exists(p)) return List.of();
    try {
      final List<String> lines = Files.readAllLines(p, StandardCharsets.UTF_8);
      final List<Run> runs = new ArrayList<>();
      for (int i = lines.size() - 1; i >= 0 && runs.size() < limit; i--) {
        if (!lines.get(i).isBlank()) runs.add(JSON.readValue(lines.get(i), Run.class));
      }
      return runs;
    } catch (IOException e) {
      log.warn("Jobs: can't read {}: {}", p, e.getMessage());
      return List.of();
    }
  }

  private void record(final Run run) {
    synchronized (stateLock) {
      try {
        Files.createDirectories(dir());
        final Path p = dir().resolve(run.job() + ".jsonl");
        final List<String> lines =
            Files.exists(p)
                ? new ArrayList<>(Files.readAllLines(p, StandardCharsets.UTF_8))
                : new ArrayList<>();
        lines.add(JSON.writeValueAsString(run));
        final List<String> kept =
            lines.subList(Math.max(0, lines.size() - Math.max(1, props.getKeep())), lines.size());
        final Path tmp = p.resolveSibling(p.getFileName() + ".tmp");
        Files.write(tmp, kept, StandardCharsets.UTF_8);
        Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        if (!"SKIPPED".equals(run.outcome()))
          saveState(run.job(), "lastRun", run.startedAt().toString());
      } catch (IOException e) {
        log.warn("Jobs: can't record a run of {}: {}", run.job(), e.getMessage());
      }
    }
  }

  private ObjectNode state(final String name) {
    synchronized (stateLock) {
      final ObjectNode all = readState();
      return all.has(name) && all.get(name).isObject()
          ? (ObjectNode) all.get(name)
          : JSON.createObjectNode();
    }
  }

  private void saveState(final String name, final String key, final String value)
      throws IOException {
    synchronized (stateLock) {
      final ObjectNode all = readState();
      final ObjectNode job =
          all.has(name) && all.get(name).isObject()
              ? (ObjectNode) all.get(name)
              : all.putObject(name);
      job.put(key, value);
      Files.createDirectories(dir());
      final Path p = dir().resolve(STATE_FILE);
      final Path tmp = p.resolveSibling(STATE_FILE + ".tmp");
      JSON.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), all);
      Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
  }

  private ObjectNode readState() {
    final Path p = dir().resolve(STATE_FILE);
    try {
      if (Files.exists(p) && JSON.readTree(p.toFile()) instanceof ObjectNode o) return o;
    } catch (IOException e) {
      log.warn("Jobs: can't read {}: {}", p, e.getMessage());
    }
    return JSON.createObjectNode();
  }

  private boolean missed(final JobSpec job) {
    final String last = state(job.name()).path("lastRun").asText("");
    if (last.isEmpty()) return false;
    final ZonedDateTime next =
        CronExpression.parse(job.cron()).next(Instant.parse(last).atZone(job.zone()));
    return next != null && next.toInstant().isBefore(Instant.now());
  }

  private Path dir() {
    return Path.of(props.getDir());
  }

  private ZoneId defaultZone() {
    return props.getZone().isBlank() ? ZoneId.systemDefault() : ZoneId.of(props.getZone());
  }

  private static long secondsSince(final Instant start) {
    return java.time.Duration.between(start, Instant.now()).toSeconds();
  }

  private static String cut(final String text) {
    return text.length() <= MAX_STORED_ANSWER
        ? text
        : text.substring(0, MAX_STORED_ANSWER) + "\n[cut]";
  }

  /** Stops every schedule (shutdown, tests). */
  public void stop() {
    scheduled.values().forEach(f -> f.cancel(false));
    scheduled.clear();
  }

  /**
   * The names of the scheduled jobs (tests).
   *
   * @return the names
   */
  List<String> scheduledNames() {
    return Collections.unmodifiableList(new ArrayList<>(new LinkedHashMap<>(scheduled).keySet()));
  }
}
