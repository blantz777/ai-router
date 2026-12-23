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
package net.blantz.airouter.gate;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Priority")
class PriorityTest {

  @Test
  @DisplayName("header values parse case-insensitively; anything else is interactive")
  void fromHeader() {
    assertEquals(Priority.BACKGROUND, Priority.fromHeader("background"));
    assertEquals(Priority.VISION, Priority.fromHeader(" Vision "));
    assertEquals(Priority.INTERACTIVE, Priority.fromHeader("INTERACTIVE"));
    assertEquals(Priority.INTERACTIVE, Priority.fromHeader("urgent"));
    assertEquals(Priority.INTERACTIVE, Priority.fromHeader(null));
    assertEquals("background", Priority.BACKGROUND.tag());
    assertEquals("X-Cluster-Priority", Priority.HEADER);
  }
}
