package com.lantz.airouter.config;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import org.jspecify.annotations.Nullable;

/**
 * Whether a caller is on the router's own host: loopback or one of this machine's addresses. Used
 * to keep code search (Ai-router#24) and the jobs' run endpoint (cluster-build#11) off the rest of
 * the LAN.
 */
public final class ThisHost {

  private ThisHost() {}

  /**
   * Whether an address is this host's.
   *
   * @param remoteAddress the caller's address ({@code HttpServletRequest.getRemoteAddr()})
   * @return {@code true} for loopback or one of this machine's addresses
   */
  public static boolean is(final String remoteAddress) {
    final InetAddress caller = literal(remoteAddress);
    return caller != null && (caller.isLoopbackAddress() || isOwn(caller));
  }

  /**
   * An IP literal as an address, without a DNS lookup.
   *
   * @param address the text
   * @return the address, or {@code null} when it isn't an IP literal
   */
  public static @Nullable InetAddress literal(final String address) {
    if (address == null || address.isBlank() || !address.matches("[0-9a-fA-F:.%\\[\\]]+")) {
      return null;
    }
    try {
      return InetAddress.getByName(address);
    } catch (UnknownHostException e) {
      return null;
    }
  }

  private static boolean isOwn(final InetAddress caller) {
    try {
      return NetworkInterface.getByInetAddress(caller) != null;
    } catch (SocketException e) {
      return false;
    }
  }
}
