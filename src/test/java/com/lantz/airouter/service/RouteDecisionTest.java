package com.lantz.airouter.service;

import static com.lantz.airouter.service.RoutingFixture.plain;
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
