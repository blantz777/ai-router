package com.lantz.airouter.config;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("ThisHost")
class ThisHostTest {

  @Test
  @DisplayName("loopback is this host; another address, a name or nothing is not")
  void rule() {
    assertTrue(ThisHost.is("127.0.0.1"));
    assertTrue(ThisHost.is("::1"));
    assertFalse(ThisHost.is("10.255.255.254"));
    assertFalse(ThisHost.is("example.com"));
    assertFalse(ThisHost.is(null));
    assertFalse(ThisHost.is(""));
    assertNull(ThisHost.literal("1.2.3.999"));
  }
}
