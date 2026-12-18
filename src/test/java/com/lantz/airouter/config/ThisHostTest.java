package com.lantz.airouter.config;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import org.junit.jupiter.api.Assumptions;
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

  // Looking a name up could ask the network, and "localhost" would then pass for the caller.
  @Test
  @DisplayName("a host name is no IP literal, even one that resolves without the network")
  void aHostNameIsNotAnAddressEvenWhenItResolvesLocally() {
    assertNull(ThisHost.literal("localhost"));
    assertNotNull(ThisHost.literal("127.0.0.1"));
  }

  @Test
  @DisplayName("one of this machine's own non-loopback addresses is this host")
  void oneOfThisMachinesOwnAddressesIsThisHost() throws Exception {
    String own = null;
    for (final NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
      for (final InetAddress a : Collections.list(nic.getInetAddresses())) {
        if (a instanceof Inet4Address && !a.isLoopbackAddress()) own = a.getHostAddress();
      }
    }
    Assumptions.assumeTrue(own != null, "no non-loopback IPv4 address");
    assertTrue(ThisHost.is(own));
  }
}
