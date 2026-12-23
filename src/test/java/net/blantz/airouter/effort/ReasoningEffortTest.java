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
package net.blantz.airouter.effort;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ReasoningEffortTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private static String of(final String json) throws Exception {
    return ReasoningEffort.fromRequest(MAPPER.readTree(json));
  }

  @Test
  @DisplayName("each protocol's effort setting becomes a gpt-oss level")
  void fromRequest() {
    assertAll(
        () -> assertEquals("high", of("{\"reasoning_effort\":\"high\"}"), "OpenAI"),
        () -> assertEquals("low", of("{\"reasoning_effort\":\"minimal\"}")),
        () -> assertEquals("low", of("{\"reasoning_effort\":\"none\"}")),
        () -> assertEquals("medium", of("{\"reasoning\":{\"effort\":\"medium\"}}"), "Responses"),
        () -> assertEquals("high", of("{\"output_config\":{\"effort\":\"xhigh\"}}"), "Anthropic"),
        () -> assertEquals("high", of("{\"output_config\":{\"effort\":\"max\"}}")),
        () -> assertEquals("low", of("{\"thinking\":{\"type\":\"disabled\"}}")),
        () ->
            assertEquals(
                "medium", of("{\"thinking\":{\"type\":\"enabled\",\"budget_tokens\":8000}}")),
        () ->
            assertEquals(
                "high", of("{\"thinking\":{\"type\":\"enabled\",\"budget_tokens\":20000}}")),
        () -> assertNull(of("{\"thinking\":{\"type\":\"adaptive\"}}")),
        () ->
            assertEquals(
                "low",
                of("{\"generationConfig\":{\"thinkingConfig\":{\"thinkingLevel\":\"low\"}}}"),
                "Gemini"),
        () ->
            assertEquals(
                "low", of("{\"generationConfig\":{\"thinkingConfig\":{\"thinkingBudget\":0}}}")),
        () -> assertNull(of("{\"generationConfig\":{\"thinkingConfig\":{\"thinkingBudget\":-1}}}")),
        () -> assertNull(of("{\"generationConfig\":{\"thinkingConfig\":{}}}")),
        () -> assertEquals("high", of("{\"think\":\"high\"}"), "Ollama"),
        () -> assertEquals("low", of("{\"think\":false}")),
        () -> assertNull(of("{\"think\":true}")),
        () -> assertNull(of("{\"reasoning_effort\":\"lots\"}")),
        () -> assertNull(of("{}")),
        () -> assertNull(of("[]")),
        () -> assertNull(ReasoningEffort.fromRequest(null)),
        () -> assertNull(ReasoningEffort.normalize(null)));
  }

  @Test
  @DisplayName("an effort is held for the work on this thread, then let go")
  void during() {
    final String[] seen = new String[2];
    ReasoningEffort.during(
        "low",
        () -> {
          ReasoningEffort.during("high", () -> seen[0] = ReasoningEffort.current());
          seen[1] = ReasoningEffort.current();
        });
    assertAll(
        () -> assertEquals("high", seen[0]),
        () -> assertEquals("low", seen[1], "the outer one comes back"),
        () -> assertNull(ReasoningEffort.current()),
        () -> assertTrue(ReasoningEffort.takesLevels("gpt-oss:120b")),
        () -> assertFalse(ReasoningEffort.takesLevels("qwen3.5:4b")),
        () -> assertFalse(ReasoningEffort.takesLevels(null)));
  }

  @Test
  @DisplayName("budget thresholds: under 4096 low, under 16384 medium, else high")
  void budgetEdges() {
    assertAll(
        () -> assertEquals("low", ReasoningEffort.ofBudget(0)),
        () -> assertEquals("low", ReasoningEffort.ofBudget(4095)),
        () -> assertEquals("medium", ReasoningEffort.ofBudget(4096)),
        () -> assertEquals("medium", ReasoningEffort.ofBudget(16_383)),
        () -> assertEquals("high", ReasoningEffort.ofBudget(16_384)),
        () -> assertNull(ReasoningEffort.ofBudget(-1)));
  }

  @Test
  @DisplayName("Anthropic thinking needs type enabled and a numeric budget")
  void anthropicThinkingNeedsBoth() {
    assertAll(
        () -> assertNull(of("{\"thinking\":{\"type\":\"other\",\"budget_tokens\":8000}}")),
        () -> assertNull(of("{\"thinking\":{\"budget_tokens\":8000}}")),
        () -> assertNull(of("{\"thinking\":{\"type\":\"enabled\",\"budget_tokens\":\"8000\"}}")),
        () -> assertNull(of("{\"thinking\":{\"type\":\"enabled\"}}")));
  }
}
