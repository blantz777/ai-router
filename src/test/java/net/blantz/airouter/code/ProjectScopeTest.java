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
package net.blantz.airouter.code;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("ProjectScope")
class ProjectScopeTest {

  private final ProjectScope scope = new ProjectScope();

  @Test
  @DisplayName("a session's repo is found by its id or by an agent's suffixed memory id")
  void lookups() {
    assertTrue(scope.set("openai:abc", " Ai-router "));
    assertAll(
        () -> assertEquals(Optional.of("Ai-router"), scope.repoFor("openai:abc")),
        () -> assertEquals(Optional.of("Ai-router"), scope.repoFor("openai:abc:c1")),
        () -> assertEquals(Optional.empty(), scope.repoFor("openai:other")),
        () -> assertEquals(Optional.empty(), scope.repoFor("nocolon")),
        () -> assertEquals(Optional.empty(), scope.repoFor(null)));
    scope.clear("openai:abc");
    scope.clear(null);
    assertEquals(Optional.empty(), scope.repoFor("openai:abc"));
  }

  @Test
  @DisplayName("blank, malformed or missing values set no scope")
  void rejects() {
    assertAll(
        () -> assertFalse(scope.set("s", null)),
        () -> assertFalse(scope.set("s", " ")),
        () -> assertFalse(scope.set("s", "../etc")),
        () -> assertFalse(scope.set(null, "Ai-router")),
        () -> assertEquals(Optional.empty(), scope.repoFor("s")));
  }

  @org.junit.jupiter.api.Test
  @org.junit.jupiter.api.DisplayName("two requests of a session: the first to end leaves the scope")
  void counted() {
    scope.set("s", "spock");
    scope.set("s", "spock");
    scope.clear("s");
    org.junit.jupiter.api.Assertions.assertEquals(
        java.util.Optional.of("spock"), scope.repoFor("s"));
    scope.clear("s");
    org.junit.jupiter.api.Assertions.assertEquals(java.util.Optional.empty(), scope.repoFor("s"));
    scope.clear("s");
  }
}
