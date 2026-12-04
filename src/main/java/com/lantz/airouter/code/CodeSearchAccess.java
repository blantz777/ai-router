package com.lantz.airouter.code;

import com.lantz.airouter.config.ThisHost;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Who may search the code index (Ai-router#24): {@code /api/code/search} and the {@code
 * search_code} MCP tool serve the user's source to whoever asks, so only callers on the router's
 * own host (loopback, or one of its own addresses: Claude Code, the CLI, scripts there) and Spock's
 * host ({@code cluster.spock.url}) may. Every other LAN client is refused. The durable-memory page
 * uses the same rule, so this bean exists even with {@code cluster.code-search.enabled=false}
 * (before 2026-11-28 the router then failed to start).
 */
@Component
public class CodeSearchAccess {

  private final @Nullable String spockHost;
  private final Function<String, InetAddress[]> resolver;

  /**
   * Creates the check.
   *
   * @param spockUrl Spock's URL ({@code cluster.spock.url}); blank for none
   */
  @org.springframework.beans.factory.annotation.Autowired
  public CodeSearchAccess(@Value("${cluster.spock.url:}") final String spockUrl) {
    this(spockUrl, CodeSearchAccess::resolve);
  }

  CodeSearchAccess(final String spockUrl, final Function<String, InetAddress[]> resolver) {
    this.spockHost = host(spockUrl);
    this.resolver = resolver;
  }

  /**
   * Whether a caller may search the code.
   *
   * @param remoteAddress the caller's address ({@code HttpServletRequest.getRemoteAddr()})
   * @return {@code true} for this host or Spock's
   */
  public boolean allowed(final String remoteAddress) {
    if (ThisHost.is(remoteAddress)) return true;
    final InetAddress caller = ThisHost.literal(remoteAddress);
    if (caller == null || spockHost == null) return false;
    for (final InetAddress a : resolver.apply(spockHost)) {
      if (a.equals(caller)) return true;
    }
    return false;
  }

  private static @Nullable String host(final String url) {
    if (url == null || url.isBlank()) return null;
    try {
      return URI.create(url.strip()).getHost();
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  private static InetAddress[] resolve(final String host) {
    try {
      return InetAddress.getAllByName(host);
    } catch (UnknownHostException e) {
      return new InetAddress[0];
    }
  }
}
