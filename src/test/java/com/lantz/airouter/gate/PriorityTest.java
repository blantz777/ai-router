package com.lantz.airouter.gate;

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
