package com.lantz.airouter.code;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("CodeSearchAccess")
class CodeSearchAccessTest {

  private static InetAddress[] addresses(final String... ips) {
    final InetAddress[] out = new InetAddress[ips.length];
    for (int i = 0; i < ips.length; i++) {
      try {
        out[i] = InetAddress.getByName(ips[i]);
      } catch (java.net.UnknownHostException e) {
        throw new IllegalStateException(e);
      }
    }
    return out;
  }

  @Test
  @DisplayName("loopback, this host's own addresses and Spock's host may search; others may not")
  void rule() throws Exception {
    final CodeSearchAccess access =
        new CodeSearchAccess(
            "http://spock.example:8083",
            h -> "spock.example".equals(h) ? addresses("10.9.9.9") : addresses());
    assertTrue(access.allowed("127.0.0.1"));
    assertTrue(access.allowed("0:0:0:0:0:0:0:1"));
    assertTrue(access.allowed("10.9.9.9"));
    assertFalse(access.allowed("10.9.9.8"));
    assertFalse(access.allowed(null));
    assertFalse(access.allowed(" "));
    assertFalse(access.allowed("not-an-address"));
    assertFalse(access.allowed("1.2.3.999"));
    for (final NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
      for (final InetAddress a : Collections.list(ni.getInetAddresses())) {
        if (!a.isLoopbackAddress() && a.getAddress().length == 4) {
          assertTrue(access.allowed(a.getHostAddress()), a.getHostAddress());
        }
      }
    }
  }

  @Test
  @DisplayName("without Spock's URL, or with one that isn't a URL, only this host may")
  void noSpock() {
    assertFalse(new CodeSearchAccess("").allowed("10.9.9.9"));
    assertFalse(new CodeSearchAccess(null, h -> addresses()).allowed("10.9.9.9"));
    assertFalse(new CodeSearchAccess("http://bad host:1", h -> addresses()).allowed("10.9.9.9"));
    assertTrue(new CodeSearchAccess("http://localhost:8083").allowed("127.0.0.1"));
    assertFalse(new CodeSearchAccess("http://no-such-host.invalid:8083").allowed("10.9.9.9"));
  }
}
