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

import static net.blantz.airouter.service.RoutingFixture.plain;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("RouteDecision")
class RouteDecisionTest {

  @Test
  @DisplayName("a :scorer session is a scorer; another or none isn't")
  void scorer() {
    assertTrue(plain("q", "s" + RouteDecision.SCORER_SUFFIX).isScorer());
    assertFalse(plain("q", "s").isScorer());
    assertFalse(plain("q", null).isScorer());
  }
}
