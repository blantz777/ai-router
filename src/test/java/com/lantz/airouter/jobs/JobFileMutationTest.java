package com.lantz.airouter.jobs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.List;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@DisplayName("JobFile (exact cuts)")
class JobFileMutationTest {

  private static final ZoneId UTC = ZoneId.of("UTC");

  @TempDir Path dir;

  private String retired(final JobFile f) throws Exception {
    final String all = Files.readString(f.retiredPath());
    return all.substring(all.indexOf('\n') + 1);
  }

  @Test
  @DisplayName("a non-map entry's error says so")
  void notAMap() throws Exception {
    final Path p = dir.resolve("jobs.yaml");
    Files.writeString(p, "jobs:\n  - just text\n");
    assertEquals(
        List.of("not a map: just text"),
        new JobFile(p).load(UnaryOperator.identity(), UTC).errors());
  }

  @Test
  @DisplayName("an entry keeps its blank and comment lines inside; trailing ones go to the next")
  void exactMiddle() throws Exception {
    final Path p = dir.resolve("jobs.yaml");
    Files.writeString(
        p,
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
    final JobFile f = new JobFile(p);
    assertTrue(f.retire("first", "why"));
    assertEquals("jobs:\n\n  # next\n  - name: second\n    prompt: p\n", Files.readString(p));
    assertEquals(
        "\n# why\n  - name: first\n    prompt: |\n      one\n\n      two\n# inner comment\n"
            + "      three\n",
        retired(f));
  }

  @Test
  @DisplayName("a second retire appends to the retired file, keeping the first")
  void appends() throws Exception {
    final Path p = dir.resolve("jobs.yaml");
    Files.writeString(p, "jobs:\n  - name: a\n    x: 1\n  - name: b\n    x: 2\n");
    final JobFile f = new JobFile(p);
    assertTrue(f.retire("a", "one"));
    assertTrue(f.retire("b", "two"));
    assertEquals("jobs:\n", Files.readString(p));
    assertEquals("\n# one\n  - name: a\n    x: 1\n\n# two\n  - name: b\n    x: 2\n", retired(f));
  }

  @Test
  @DisplayName("an entry on the first line, with a comment above it at the top, and a top key")
  void topLevel() throws Exception {
    final Path p = dir.resolve("jobs.yaml");
    Files.writeString(p, "# top\n- name: a\n  x: 1\ntail: 1\n");
    final JobFile f = new JobFile(p);
    assertTrue(f.retire("a", "w"));
    assertEquals("tail: 1\n", Files.readString(p));
    assertEquals("\n# w\n# top\n- name: a\n  x: 1\n", retired(f));

    Files.writeString(p, "- name: b\n  x: 1\n- name: c\n");
    assertTrue(f.retire("b", "w"));
    assertEquals("- name: c\n", Files.readString(p));
  }

  @Test
  @DisplayName("the last entry takes its trailing comment at the end of the file")
  void trailingAtEnd() throws Exception {
    final Path p = dir.resolve("jobs.yaml");
    Files.writeString(p, "jobs:\n  - name: a\n    x: 1\n  - name: b\n    x: 2\n  # end\n");
    final JobFile f = new JobFile(p);
    assertTrue(f.retire("b", "w"));
    assertEquals("jobs:\n  - name: a\n    x: 1\n", Files.readString(p));
    assertEquals("\n# w\n  - name: b\n    x: 2\n  # end\n", retired(f));
  }

  @Test
  @DisplayName("a line indented with other whitespace, but deeper, stays in the entry")
  void tabs() throws Exception {
    final Path p = dir.resolve("jobs.yaml");
    Files.writeString(p, "jobs:\n  - name: a\n\t\t\tx: 1\n  - name: b\n");
    final JobFile f = new JobFile(p);
    assertTrue(f.retire("a", "w"));
    assertEquals("jobs:\n  - name: b\n", Files.readString(p));
  }
}
