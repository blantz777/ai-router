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

import java.net.Inet6Address;
import java.net.InetAddress;
import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;
import net.blantz.appcommons.GuardedFetcher;

/**
 * Keeps model-chosen URLs off the router's own network (Ai-router#10): {@code fetch_page} and an
 * image tool's source URL are named by the model or by text it read, so without this they could
 * read the router's actuator, Qdrant's REST API or an Ollama node. A URL is fetched when it is
 * http(s) and its host resolves only to public addresses, or when it starts with an allowed prefix
 * (the router's own generated images, LAN pages someone listed).
 *
 * <p>The fetching is app-commons' {@link GuardedFetcher} (Ai-router#42): the address check is made
 * by the HTTP client's own name lookup, so a name that answers differently a moment later (DNS
 * rebinding) has no second lookup to answer.
 */
public final class UrlGuard {

  private UrlGuard() {}

  /**
   * Whether an address is on this network or this machine: loopback, link-local, site-local (10/8,
   * 172.16/12, 192.168/16), the any-address, multicast, or an IPv6 unique local address.
   *
   * <p>This is the cloud gate's question (is a model host on the LAN, so its calls are free?), and
   * it is narrow on purpose: there, taking a doubtful range for local would let a call out
   * uncounted. What may be fetched for a model is {@link GuardedFetcher#internal}, which is wide
   * for the same reason.
   *
   * @param address the address
   * @return whether it is local
   */
  public static boolean isLocal(final InetAddress address) {
    if (address.isLoopbackAddress()
        || address.isLinkLocalAddress()
        || address.isSiteLocalAddress()
        || address.isAnyLocalAddress()
        || address.isMulticastAddress()) {
      return true;
    }
    return address instanceof Inet6Address && (address.getAddress()[0] & 0xfe) == 0xfc;
  }

  /**
   * A fetcher for URLs a model chose.
   *
   * @param max the largest answer taken, in bytes
   * @param timeout how long one request may wait
   * @param allowed URL prefixes that may be fetched even though they are local, asked each time
   * @return the fetcher
   */
  public static GuardedFetcher fetcher(
      final long max, final Duration timeout, final Supplier<List<String>> allowed) {
    return new GuardedFetcher(max, timeout).withOpen(uri -> allowed(uri.toString(), allowed.get()));
  }

  /**
   * Whether a URL starts with one of the allowed prefixes.
   *
   * @param url the URL
   * @param allowed the prefixes; blank ones allow nothing
   * @return whether it does
   */
  static boolean allowed(final String url, final List<String> allowed) {
    for (final String prefix : allowed) {
      if (!prefix.isBlank() && url.startsWith(prefix)) return true;
    }
    return false;
  }

  /**
   * Why a URL wasn't fetched, worded for a model.
   *
   * @param refused the refusal
   * @param url the URL that was asked for
   * @return a short reason
   */
  public static String why(final GuardedFetcher.Refused refused, final String url) {
    return switch (refused.reason()) {
      case NOT_A_LINK -> "only http(s) URLs with a host can be fetched: " + url;
      case NOT_PUBLIC -> "addresses on this network can't be fetched: " + url;
      case UNKNOWN_HOST -> "unknown host: " + url;
      case STATUS -> "HTTP " + refused.status() + " from " + url;
      case TOO_LARGE -> "too large: " + url;
      case TOO_MANY_REDIRECTS -> "too many redirects from " + url;
      case FAILED -> {
        final Throwable cause = refused.getCause();
        yield cause == null || cause.getMessage() == null
            ? "the download failed: " + url
            : cause.getMessage();
      }
    };
  }
}
