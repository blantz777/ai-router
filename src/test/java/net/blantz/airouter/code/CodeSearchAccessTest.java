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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.function.Function;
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
  @DisplayName("a caller that is not an IP literal is refused without looking Spock's host up")
  void aCallerWithoutAnAddressIsNotResolved() {
    final java.util.concurrent.atomic.AtomicInteger lookups =
        new java.util.concurrent.atomic.AtomicInteger();
    final CodeSearchAccess access =
        new CodeSearchAccess(
            "http://spock.example:8083",
            h -> {
              lookups.incrementAndGet();
              return addresses("10.9.9.9");
            });
    assertFalse(access.allowed("not-an-address"));
    assertFalse(access.allowed(null));
    assertEquals(0, lookups.get());
    assertTrue(access.allowed("10.9.9.9"));
    assertEquals(1, lookups.get());
  }

  @Test
  @DisplayName("without Spock's URL, or with one that isn't a URL, only this host may")
  void noSpock() {
    assertFalse(new CodeSearchAccess("").allowed("10.9.9.9"));
    assertFalse(new CodeSearchAccess(null, h -> addresses()).allowed("10.9.9.9"));
    assertFalse(new CodeSearchAccess("http://bad host:1", h -> addresses()).allowed("10.9.9.9"));
    // With no host to look up, nothing is looked up: a resolver that answers any name (even none)
    // with the caller's address must not let the caller in.
    final Function<String, InetAddress[]> any = h -> addresses("10.9.9.9");
    assertFalse(new CodeSearchAccess("", any).allowed("10.9.9.9"));
    assertFalse(new CodeSearchAccess(null, any).allowed("10.9.9.9"));
    assertFalse(new CodeSearchAccess("http://bad host:1", any).allowed("10.9.9.9"));
    assertTrue(new CodeSearchAccess("http://localhost:8083").allowed("127.0.0.1"));
    assertFalse(
        new CodeSearchAccess("http://localhost:8083").allowed("10.9.9.9"),
        "Spock's host is looked up; an address it doesn't have isn't Spock's");
    assertFalse(new CodeSearchAccess("http://no-such-host.invalid:8083").allowed("10.9.9.9"));
  }
}
