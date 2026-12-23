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

import static org.junit.jupiter.api.Assertions.*;

import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("ModelFamilies")
class ModelFamiliesTest {

  @AfterEach
  void forget() {
    ModelFamilies.clear();
  }

  @Test
  @DisplayName("gpt-oss is known by its family once its node has said; else by its name")
  void byFamily() {
    ModelFamilies.record("my-oss:latest", "gptoss");
    ModelFamilies.record("gpt-oss-lookalike:1b", "qwen3");
    ModelFamilies.record("asked:1b", " ");
    ModelFamilies.record(null, "gptoss");
    ModelFamilies.record("nothing", null);
    assertAll(
        () -> assertTrue(ReasoningEffort.takesLevels("my-oss:latest")),
        () -> assertFalse(ReasoningEffort.takesLevels("gpt-oss-lookalike:1b")),
        () -> assertTrue(ReasoningEffort.takesLevels("gpt-oss:120b"), "not read yet: by name"),
        () -> assertTrue(ModelFamilies.known("asked:1b")),
        () -> assertEquals(Optional.empty(), ModelFamilies.of("asked:1b")),
        () -> assertEquals(Optional.empty(), ModelFamilies.of("nothing")),
        () -> assertEquals(Optional.empty(), ModelFamilies.of(null)),
        () -> assertFalse(ModelFamilies.known("never")));
  }

  @Test
  @DisplayName("clear forgets every recorded family")
  void clears() {
    ModelFamilies.record("my-oss:latest", "gptoss");
    ModelFamilies.clear();
    assertAll(
        () -> assertFalse(ModelFamilies.known("my-oss:latest")),
        () -> assertEquals(Optional.empty(), ModelFamilies.of("my-oss:latest")));
  }
}
