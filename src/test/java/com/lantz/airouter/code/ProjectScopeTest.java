package com.lantz.airouter.code;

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
