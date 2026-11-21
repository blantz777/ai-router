package com.lantz.airouter.utils;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;

/**
 * Keeps model-chosen URLs off the router's own network (Ai-router#10): {@code fetch_page} and an
 * image tool's source URL are named by the model or by text it read, so without this they could
 * read the router's actuator, Qdrant's REST API or an Ollama node. A URL passes when it is http(s)
 * and its host resolves only to public addresses, or when it starts with an allowed prefix (the
 * router's own generated images, LAN pages someone listed).
 *
 * <p>The host is resolved here and again by the client that fetches, so a name that changes its
 * answer between the two (DNS rebinding) isn't caught; the LAN's own DNS is the guard there.
 */
public final class UrlGuard {

  private UrlGuard() {}

  /**
   * Whether an address is on this network or this machine: loopback, link-local, site-local (10/8,
   * 172.16/12, 192.168/16), the any-address, multicast, or an IPv6 unique local address.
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
   * Refuses a URL the router must not fetch for a model.
   *
   * @param url the URL
   * @param allowed URL prefixes that may be fetched even though they are local
   * @throws IllegalArgumentException saying why, when the URL is malformed, not http(s), or local
   */
  public static void check(final String url, final List<String> allowed) {
    for (final String prefix : allowed) {
      if (!prefix.isBlank() && url.startsWith(prefix)) return;
    }
    final URI uri;
    try {
      uri = URI.create(url);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("not a URL: " + url, e);
    }
    final String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
    if (!"http".equals(scheme) && !"https".equals(scheme) || uri.getHost() == null) {
      throw new IllegalArgumentException("only http(s) URLs with a host can be fetched: " + url);
    }
    final InetAddress[] addresses;
    try {
      addresses = InetAddress.getAllByName(uri.getHost());
    } catch (UnknownHostException e) {
      throw new IllegalArgumentException("unknown host: " + uri.getHost(), e);
    }
    for (final InetAddress address : addresses) {
      if (isLocal(address)) {
        throw new IllegalArgumentException(
            "addresses on this network can't be fetched: "
                + uri.getHost()
                + " is "
                + address.getHostAddress());
      }
    }
  }
}
