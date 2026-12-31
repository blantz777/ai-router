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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import net.blantz.airouter.jobs.JobSpec.Comment;
import net.blantz.airouter.jobs.JobSpec.Input;
import net.blantz.airouter.jobs.JobSpec.IssueRef;
import net.blantz.airouter.jobs.JobSpec.Kind;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("JobSpec")
class JobSpecTest {

  private static final ZoneId UTC = ZoneId.of("UTC");
  private static final UnaryOperator<String> RESOLVE = s -> s.replace("${host}", "http://h:1");

  private static Map<String, Object> entry(final Object... kv) {
    final Map<String, Object> m = new HashMap<>();
    for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
    return m;
  }

  @Test
  @DisplayName("reads a full prompt job, resolving placeholders")
  void full() {
    final JobSpec j =
        JobSpec.from(
            entry(
                "name", "check",
                "schedule", "0 0 9 * * MON",
                "zone", "America/New_York",
                "enabled", false,
                "catch-up", true,
                "role", "fast",
                "system", "s",
                "prompt", "p",
                "inputs", List.of(Map.of("http", "${host}/v"), Map.of("search", "q")),
                "tools", List.of("web_search"),
                "issue", "ai/Ai-router#4",
                "comment", "always",
                "attention", "yes"),
            RESOLVE,
            UTC);
    assertEquals(Kind.PROMPT, j.kind());
    assertEquals(ZoneId.of("America/New_York"), j.zone());
    assertFalse(j.enabled());
    assertTrue(j.catchUp());
    assertEquals("fast", j.role());
    assertEquals(List.of(new Input("http", "http://h:1/v"), new Input("search", "q")), j.inputs());
    assertEquals(List.of("web_search"), j.tools());
    assertEquals(new IssueRef("ai", "Ai-router", 4), j.issue());
    assertEquals("ai/Ai-router#4", j.issue().toString());
    assertEquals(Comment.ALWAYS, j.comment());
    assertEquals("yes", j.attention());
  }

  @Test
  @DisplayName("defaults: prompt kind, brainiac, enabled, no catch-up, comment on change")
  void defaults() {
    final JobSpec j =
        JobSpec.from(entry("name", "a", "schedule", "0 0 8 * * *", "prompt", "p"), RESOLVE, UTC);
    assertEquals(Kind.PROMPT, j.kind());
    assertEquals("brainiac", j.role());
    assertTrue(j.enabled());
    assertFalse(j.catchUp());
    assertEquals(UTC, j.zone());
    assertEquals(Comment.CHANGE, j.comment());
    assertNull(j.issue());
    assertEquals(List.of(), j.inputs());
    assertEquals("", j.system());
  }

  @Test
  @DisplayName("a briefing job needs no prompt")
  void briefing() {
    assertEquals(
        Kind.BRIEFING,
        JobSpec.from(
                entry("name", "briefing", "kind", "briefing", "schedule", "0 0 8 * * *"),
                RESOLVE,
                UTC)
            .kind());
  }

  @Test
  @DisplayName("refuses bad names, schedules, roles, inputs, issues and missing prompts")
  void invalid() {
    assertThrows(
        IllegalArgumentException.class,
        () -> JobSpec.from(entry("schedule", "0 0 8 * * *", "prompt", "p"), RESOLVE, UTC));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            JobSpec.from(
                entry("name", "Bad Name", "schedule", "0 0 8 * * *", "prompt", "p"), RESOLVE, UTC));
    assertThrows(
        IllegalArgumentException.class,
        () -> JobSpec.from(entry("name", "a", "schedule", "daily", "prompt", "p"), RESOLVE, UTC));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            JobSpec.from(
                entry("name", "a", "schedule", "0 0 8 * * *", "prompt", "p", "role", "coder"),
                RESOLVE,
                UTC));
    assertThrows(
        IllegalArgumentException.class,
        () -> JobSpec.from(entry("name", "a", "schedule", "0 0 8 * * *"), RESOLVE, UTC));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            JobSpec.from(
                entry(
                    "name", "a", "schedule", "0 0 8 * * *", "prompt", "p", "inputs", List.of("x")),
                RESOLVE,
                UTC));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            JobSpec.from(
                entry(
                    "name",
                    "a",
                    "schedule",
                    "0 0 8 * * *",
                    "prompt",
                    "p",
                    "inputs",
                    List.of(Map.of("ftp", "x"))),
                RESOLVE,
                UTC));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            JobSpec.from(
                entry(
                    "name", "a", "schedule", "0 0 8 * * *", "prompt", "p", "issue", "Ai-router 4"),
                RESOLVE,
                UTC));
  }

  @Test
  @DisplayName("an input map with two pairs is refused")
  void twoPairInput() {
    final IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                JobSpec.from(
                    entry(
                        "name",
                        "a",
                        "schedule",
                        "0 0 8 * * *",
                        "prompt",
                        "p",
                        "inputs",
                        List.of(Map.of("http", "x", "search", "y"))),
                    RESOLVE,
                    UTC));
    assertEquals("a: each input is one 'type: value' pair", e.getMessage());
  }

  private static JobSpec withInputs(final Object... inputs) {
    return JobSpec.from(
        entry("name", "a", "schedule", "0 0 8 * * *", "prompt", "p", "inputs", List.of(inputs)),
        RESOLVE,
        UTC);
  }

  @Test
  @DisplayName("an input may name its own limit, from 1,000 to 60,000 characters")
  void inputLimit() {
    assertEquals(
        List.of(
            new Input("http", "x", 1_000),
            new Input("fetch", "y", 60_000),
            new Input("search", "q")),
        withInputs(
                Map.of("http", "x", "limit", 1000),
                Map.of("fetch", "y", "limit", " 60000 "),
                Map.of("search", "q"))
            .inputs());
    assertEquals(0, new Input("http", "x").limit());
  }

  @Test
  @DisplayName("a limit out of range or not a number, or a limit alone, is refused")
  void badInputLimit() {
    for (final Object bad : List.of(999, 60_001, "many")) {
      final IllegalArgumentException e =
          assertThrows(
              IllegalArgumentException.class, () -> withInputs(Map.of("http", "x", "limit", bad)));
      assertEquals(
          "a: an input's limit '" + bad + "' must be a number from 1000 to 60000", e.getMessage());
    }
    for (final Object bad :
        List.of(Map.of("limit", 2000), Map.of("http", "x", "fetch", "y", "limit", 2000))) {
      final IllegalArgumentException e =
          assertThrows(IllegalArgumentException.class, () -> withInputs(bad));
      assertEquals("a: each input is one 'type: value' pair", e.getMessage());
    }
  }
}
