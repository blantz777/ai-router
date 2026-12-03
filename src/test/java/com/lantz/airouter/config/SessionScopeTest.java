package com.lantz.airouter.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("SessionScope")
class SessionScopeTest {

  /** The scope under test, with its protected methods. */
  private static final class Scope extends SessionScope<String> {}

  @Test
  @DisplayName("a session's value is found by its id and by id:suffix, until its last clear")
  void holdsPerRequest() {
    final Scope scope = new Scope();
    assertFalse(scope.hold(null, "nothing"));
    assertTrue(scope.hold("s", "a"));
    assertEquals(Optional.of("a"), scope.valueFor("s"));
    assertEquals(Optional.of("a"), scope.valueFor("s:critic"));
    assertEquals(Optional.empty(), scope.valueFor("t"));
    assertEquals(Optional.empty(), scope.valueFor("t:critic"));
    assertEquals(Optional.empty(), scope.valueFor(null));
    // A second request of the session: the newer value, held until both end.
    assertTrue(scope.hold("s", "b"));
    assertEquals(Optional.of("b"), scope.valueFor("s"));
    scope.clear("s");
    assertEquals(Optional.of("b"), scope.valueFor("s"));
    scope.clear(null);
    scope.clear("other");
    scope.clear("s");
    assertEquals(Optional.empty(), scope.valueFor("s"));
  }

  @Test
  @DisplayName(
      "a held value is found as is for an id with a colon, and a leading colon is no suffix")
  void colons() {
    final Scope scope = new Scope();
    scope.hold("a:b", "exact");
    scope.hold("", "blank");
    assertEquals(Optional.of("exact"), scope.valueFor("a:b"));
    assertEquals(Optional.of("exact"), scope.valueFor("a:b:c"));
    assertEquals(Optional.empty(), scope.valueFor(":x"));
    assertEquals(Optional.of("blank"), scope.valueFor(""));
  }

  @Test
  @DisplayName("three requests need three clears")
  void counts() {
    final Scope scope = new Scope();
    scope.hold("s", "v");
    scope.hold("s", "v");
    scope.hold("s", "v");
    scope.clear("s");
    scope.clear("s");
    assertEquals(Optional.of("v"), scope.valueFor("s"));
    scope.clear("s");
    assertEquals(Optional.empty(), scope.valueFor("s"));
  }
}
