package com.lantz.airouter.jobs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.List;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@DisplayName("JobFile")
class JobFileTest {

  private static final ZoneId UTC = ZoneId.of("UTC");
  private static final UnaryOperator<String> SAME = UnaryOperator.identity();

  @TempDir Path dir;

  @Test
  @DisplayName("copies the bundled jobs when the file is missing, and reads them")
  void bundled() throws Exception {
    final JobFile f = new JobFile(dir.resolve("sub/jobs.yaml"));
    final JobFile.Loaded loaded =
        f.load(
            s ->
                s.replace("${cluster.ollama.ultra128.url}", "http://a")
                    .replace("${cluster.ollama.image.url}", "http://b"),
            UTC);
    assertTrue(Files.exists(f.path()));
    assertEquals(
        List.of("briefing", "ollama-image-check"),
        loaded.jobs().stream().map(JobSpec::name).toList());
    assertEquals(List.of(), loaded.errors());
    assertEquals("http://a/api/version", loaded.jobs().get(1).inputs().get(0).value());
    assertEquals(dir.resolve("sub/jobs-retired.yaml"), f.retiredPath());
  }

  @Test
  @DisplayName("leaves out invalid entries, a repeated name and a non-map entry, with errors")
  void errors() throws Exception {
    final Path p = dir.resolve("jobs.yaml");
    Files.writeString(
        p,
        """
        jobs:
          - name: a
            schedule: "0 0 8 * * *"
            prompt: p
          - name: a
            schedule: "0 0 8 * * *"
            prompt: p
          - name: b
            schedule: never
          - just text
        """);
    final JobFile.Loaded loaded = new JobFile(p).load(SAME, UTC);
    assertEquals(1, loaded.jobs().size());
    assertEquals(3, loaded.errors().size());
  }

  @Test
  @DisplayName("a file without a jobs list is an error; an empty file has no jobs")
  void shape() throws Exception {
    final Path p = dir.resolve("jobs.yaml");
    Files.writeString(p, "other: 1\n");
    assertEquals(1, new JobFile(p).load(SAME, UTC).errors().size());
    Files.writeString(p, "");
    final JobFile.Loaded empty = new JobFile(p).load(SAME, UTC);
    assertEquals(List.of(), empty.jobs());
    assertEquals(List.of(), empty.errors());
  }

  @Test
  @DisplayName("retire cuts the entry and its comments out, keeps the rest, appends to retired")
  void retire() throws Exception {
    final Path p = dir.resolve("jobs.yaml");
    Files.writeString(
        p,
        """
        # header
        jobs:
          # first job
          - name: first
            schedule: "0 0 8 * * *"
            prompt: |
              line one
              line two

          # the watch
          - name: "watch"
            schedule: "0 0 9 * * MON"
            issue: ai/Ai-router#4
            prompt: p
          # last one
          - name: last
            schedule: "0 0 10 * * *"
            prompt: p
        tail: 1
        """);
    final JobFile f = new JobFile(p);
    assertTrue(f.retire("watch", "retired today: ai/Ai-router#4 was closed"));
    final String kept = Files.readString(p);
    assertFalse(kept.contains("watch"));
    assertTrue(
        kept.contains("# first job") && kept.contains("line two") && kept.contains("# last one"));
    assertTrue(kept.contains("tail: 1"));
    assertEquals(
        List.of("first", "last"), f.load(SAME, UTC).jobs().stream().map(JobSpec::name).toList());
    final String retired = Files.readString(f.retiredPath());
    assertTrue(retired.startsWith("# Jobs the router retired"));
    assertTrue(
        retired.contains(
            "# retired today: ai/Ai-router#4 was closed\n  # the watch\n  - name: \"watch\""));

    assertTrue(f.retire("last", "again"));
    assertTrue(Files.readString(p).contains("tail: 1"));
    assertTrue(Files.readString(f.retiredPath()).contains("# again"));
    assertFalse(f.retire("missing", "x"));
  }

  @Test
  @DisplayName("retire of the file's last entry takes it to the end")
  void retireLast() throws Exception {
    final Path p = dir.resolve("jobs.yml");
    Files.writeString(
        p,
        "jobs:\n  - name: a\n    schedule: \"0 0 8 * * *\"\n    prompt: p\n  - name: b\n    schedule: \"0 0 8 * * *\"\n    prompt: p\n");
    final JobFile f = new JobFile(p);
    assertEquals(dir.resolve("jobs-retired.yml"), f.retiredPath());
    assertTrue(f.retire("b", "gone"));
    assertEquals(
        "jobs:\n  - name: a\n    schedule: \"0 0 8 * * *\"\n    prompt: p\n", Files.readString(p));
  }
}
