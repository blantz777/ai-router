package com.lantz.airouter.config;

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
