package com.lantz.airouter.utils;

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetAddress;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("UrlGuard")
class UrlGuardTest {

  @ParameterizedTest(name = "{0} is local")
  @ValueSource(
      strings = {
        "127.0.0.1", "10.0.0.247", "172.16.4.1", "192.168.1.5", "169.254.169.254", "0.0.0.0",
        "224.0.0.1", "::1", "fe80::1", "fd12:3456::1", "fc00::1", "::"
      })
  void local(final String ip) throws Exception {
    assertTrue(UrlGuard.isLocal(InetAddress.getByName(ip)));
  }

  @ParameterizedTest(name = "{0} is public")
  @ValueSource(strings = {"8.8.8.8", "1.1.1.1", "2001:4860:4860::8888", "172.32.0.1"})
  void publicAddress(final String ip) throws Exception {
    assertFalse(UrlGuard.isLocal(InetAddress.getByName(ip)));
  }

  @ParameterizedTest(name = "refuses {0}")
  @ValueSource(
      strings = {
        "http://127.0.0.1:8080/actuator",
        "http://localhost:6333/collections",
        "http://10.0.0.247:11434/api/tags",
        "https://[::1]/x",
        "http://169.254.169.254/latest/meta-data"
      })
  void refusesLocal(final String url) {
    final var e =
        assertThrows(IllegalArgumentException.class, () -> UrlGuard.check(url, List.of()));
    assertTrue(e.getMessage().startsWith("addresses on this network can't be fetched"));
  }

  @Test
  void publicIpPasses() {
    assertDoesNotThrow(() -> UrlGuard.check("https://8.8.8.8/x", List.of()));
  }

  @Test
  void allowedPrefixPasses() {
    assertDoesNotThrow(
        () ->
            UrlGuard.check(
                "http://127.0.0.1:8080/images/a.png",
                List.of("", "http://127.0.0.1:8080/images/")));
  }

  @ParameterizedTest(name = "refuses {0} as not http(s)")
  @ValueSource(strings = {"file:///etc/passwd", "ftp://example.com/x", "/relative", "http:///x"})
  void refusesScheme(final String url) {
    final var e =
        assertThrows(IllegalArgumentException.class, () -> UrlGuard.check(url, List.of()));
    assertTrue(e.getMessage().startsWith("only http(s)"));
  }

  @Test
  void malformed() {
    final var e =
        assertThrows(IllegalArgumentException.class, () -> UrlGuard.check("http://a b", List.of()));
    assertTrue(e.getMessage().startsWith("not a URL"));
  }

  @Test
  void unknownHost() {
    final var e =
        assertThrows(
            IllegalArgumentException.class,
            () -> UrlGuard.check("http://no-such-host.invalid/x", List.of()));
    assertTrue(e.getMessage().startsWith("unknown host"));
  }
}
