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
package net.blantz.airouter.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("ToolMatchText")
class ToolMatchTextTest {

  @Test
  @DisplayName("drops fenced blocks of any fence length, keeping the typed words")
  void dropsFencedBlocks() {
    final String spock =
        "What files are imported in this class?\n\n"
            + "```java src/main/java/ConfigController.java\n"
            + "/** Creates the controller for the app. */\nclass ConfigController {}\n"
            + "```\n\n"
            + "If you change any of these files, give the whole updated file.";
    assertEquals(
        "What files are imported in this class?\n\n\n"
            + "If you change any of these files, give the whole updated file.",
        ToolMatchText.of(spock));
    assertEquals("a\n\nb", ToolMatchText.of("a\n````md\n```inner```\n````\n\n~~~\ncode\n~~~\nb"));
  }

  @Test
  @DisplayName("an unclosed fence hides the rest; only code, null or empty give empty text")
  void edgeCases() {
    assertEquals("review this", ToolMatchText.of("review this\n```java\nclass A {}"));
    assertEquals("", ToolMatchText.of("```java A.java\nclass A {}\n```"));
    assertEquals("", ToolMatchText.of(null));
    assertEquals("", ToolMatchText.of(""));
    assertEquals("plain `inline` code stays", ToolMatchText.of("plain `inline` code stays"));
  }
}
