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
package net.blantz.airouter.utils;

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetAddress;
import java.time.Duration;
import java.util.List;
import net.blantz.appcommons.GuardedFetcher;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("UrlGuard")
class UrlGuardTest {

  @ParameterizedTest(name = "{0} is local")
  @ValueSource(
      strings = {
        "127.0.0.1",
        "10.0.0.247",
        "172.16.4.1",
        "192.168.1.5",
        "169.254.169.254",
        "0.0.0.0",
        "224.0.0.1",
        "::1",
        "fe80::1",
        "fd12:3456::1",
        "fd00::1",
        "fc00::1",
        "::"
      })
  void local(final String ip) throws Exception {
    assertTrue(UrlGuard.isLocal(InetAddress.getByName(ip)));
  }

  @ParameterizedTest(name = "{0} is public")
  // 252.1.2.3 starts with the byte an IPv6 unique local address starts with; it is not one.
  @ValueSource(strings = {"8.8.8.8", "1.1.1.1", "2001:4860:4860::8888", "172.32.0.1", "252.1.2.3"})
  void publicAddress(final String ip) throws Exception {
    assertFalse(UrlGuard.isLocal(InetAddress.getByName(ip)));
  }

  @ParameterizedTest(name = "{0} is not local for the cloud gate, but is never fetched")
  @ValueSource(strings = {"100.64.0.1", "64:ff9b::a00:f7", "2002:a00:f7::1", "198.18.0.1"})
  void doubtfulRanges(final String ip) throws Exception {
    assertFalse(UrlGuard.isLocal(InetAddress.getByName(ip)));
    assertTrue(GuardedFetcher.internal(InetAddress.getByName(ip)));
  }

  private static GuardedFetcher.Refused refused(final String url, final List<String> allowed) {
    return assertThrows(
        GuardedFetcher.Refused.class,
        () -> UrlGuard.fetcher(1024, Duration.ofSeconds(2), () -> allowed).get(url));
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
    assertEquals(
        "addresses on this network can't be fetched: " + url,
        UrlGuard.why(refused(url, List.of()), url));
  }

  @Test
  void allowedPrefixIsFetchedThoughLocal() {
    // Nothing listens on port 1: past the guard, the connection itself fails.
    final String url = "http://127.0.0.1:1/images/a.png";
    final var e = refused(url, List.of("", "http://127.0.0.1:1/images/"));
    assertEquals(GuardedFetcher.Reason.FAILED, e.reason());
    assertFalse(UrlGuard.why(e, url).contains("this network"));
    assertEquals(GuardedFetcher.Reason.NOT_PUBLIC, refused(url, List.of("")).reason());
  }

  @Test
  void allowedIsAPrefixMatch() {
    assertTrue(UrlGuard.allowed("http://a/b/c", List.of("http://x/", "http://a/b/")));
    assertFalse(UrlGuard.allowed("http://a/b/c", List.of("", " ", "http://a/c/")));
    assertFalse(UrlGuard.allowed("http://a/b/c", List.of()));
  }

  @ParameterizedTest(name = "refuses {0} as not http(s)")
  @ValueSource(
      strings = {
        "file:///etc/passwd",
        "ftp://example.com/x",
        "/relative",
        "http:///x",
        "http://a b"
      })
  void refusesScheme(final String url) {
    assertEquals(
        "only http(s) URLs with a host can be fetched: " + url,
        UrlGuard.why(refused(url, List.of()), url));
  }

  @Test
  void unknownHost() {
    final String url = "http://no-such-host.invalid/x";
    assertEquals("unknown host: " + url, UrlGuard.why(refused(url, List.of()), url));
  }

  @Test
  void theOtherReasonsAreWorded() {
    final String url = "http://example.com/x";
    assertEquals(
        "the download failed: " + url, UrlGuard.why(new GuardedFetcher.Refused("no"), url));
    assertEquals(
        "the download failed: " + url,
        UrlGuard.why(new GuardedFetcher.Refused("no", new java.io.IOException()), url));
    assertEquals(
        "reset",
        UrlGuard.why(new GuardedFetcher.Refused("no", new java.io.IOException("reset")), url));
  }
}
