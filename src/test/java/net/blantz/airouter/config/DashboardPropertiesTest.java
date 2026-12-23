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
package net.blantz.airouter.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("DashboardProperties")
class DashboardPropertiesTest {

  @Test
  @DisplayName("a card links to its link when set, else to its probe")
  void link() {
    final DashboardProperties.Service s = new DashboardProperties.Service();
    s.setProbe("http://h/health");
    assertEquals("http://h/health", s.getLink());
    s.setLink(" ");
    assertEquals("http://h/health", s.getLink());
    s.setLink("");
    assertEquals("http://h/health", s.getLink());
    s.setLink("http://h/");
    assertEquals("http://h/", s.getLink());
  }
}
