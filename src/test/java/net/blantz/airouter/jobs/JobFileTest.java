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

  private JobFile jobs(final String yaml) throws Exception {
    return new JobFile(Files.writeString(dir.resolve("jobs.yaml"), yaml));
  }

  private static String kept(final JobFile f) throws Exception {
    return Files.readString(f.path());
  }

  /** The retired file after its heading line. */
  private static String retired(final JobFile f) throws Exception {
    final String all = Files.readString(f.retiredPath());
    return all.substring(all.indexOf('\n') + 1);
  }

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
    assertEquals("a: name used twice", loaded.errors().get(0));
    assertEquals("not a map: just text", loaded.errors().get(2));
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

  @Test
  @DisplayName("blank and comment lines inside an entry go with it; those after it stay")
  void blankAndCommentLinesInsideAnEntryGoWithItAndThoseAfterItStay() throws Exception {
    final JobFile f =
        jobs(
            """
            jobs:
              - name: first
                prompt: |
                  one

                  two
            # inner comment
                  three

              # next
              - name: second
                prompt: p
            """);
    assertTrue(f.retire("first", "why"));
    assertEquals("jobs:\n\n  # next\n  - name: second\n    prompt: p\n", kept(f));
    assertEquals(
        "\n# why\n  - name: first\n    prompt: |\n      one\n\n      two\n# inner comment\n"
            + "      three\n",
        retired(f));
  }

  @Test
  @DisplayName("each retired job is added to the retired file under its reason")
  void eachRetiredJobIsAddedToTheRetiredFile() throws Exception {
    final JobFile f = jobs("jobs:\n  - name: a\n    x: 1\n  - name: b\n    x: 2\n");
    assertTrue(f.retire("a", "one"));
    assertTrue(f.retire("b", "two"));
    assertEquals("jobs:\n", kept(f));
    assertEquals("\n# one\n  - name: a\n    x: 1\n\n# two\n  - name: b\n    x: 2\n", retired(f));
  }

  @Test
  @DisplayName("an unindented entry goes with the comment on the file's first line, up to a key")
  void anUnindentedEntryGoesWithTheCommentAboveItUpToTheNextKey() throws Exception {
    final JobFile f = jobs("# top\n- name: a\n  x: 1\ntail: 1\n");
    assertTrue(f.retire("a", "w"));
    assertEquals("tail: 1\n", kept(f));
    assertEquals("\n# w\n# top\n- name: a\n  x: 1\n", retired(f));
  }

  @Test
  @DisplayName("an entry on the file's first line ends where the next entry starts")
  void anEntryOnTheFirstLineEndsAtTheNextEntry() throws Exception {
    final JobFile f = jobs("- name: b\n  x: 1\n- name: c\n");
    assertTrue(f.retire("b", "w"));
    assertEquals("- name: c\n", kept(f));
    assertEquals("\n# w\n- name: b\n  x: 1\n", retired(f));
  }

  @Test
  @DisplayName("the file's last entry takes the comment after it, there being nothing to own it")
  void theLastEntryTakesTheCommentAtTheEndOfTheFile() throws Exception {
    final JobFile f = jobs("jobs:\n  - name: a\n    x: 1\n  - name: b\n    x: 2\n  # end\n");
    assertTrue(f.retire("b", "w"));
    assertEquals("jobs:\n  - name: a\n    x: 1\n", kept(f));
    assertEquals("\n# w\n  - name: b\n    x: 2\n  # end\n", retired(f));
  }

  @Test
  @DisplayName("a line indented deeper with tabs is still part of the entry")
  void aLineIndentedDeeperWithTabsStaysInTheEntry() throws Exception {
    final JobFile f = jobs("jobs:\n  - name: a\n\t\t\tx: 1\n  - name: b\n");
    assertTrue(f.retire("a", "w"));
    assertEquals("jobs:\n  - name: b\n", kept(f));
  }
}
