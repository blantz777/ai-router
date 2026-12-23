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
package net.blantz.airouter.registry;

/** Whether a failure means a backend couldn't be reached, as opposed to a failed request. */
public final class Connectivity {

  private Connectivity() {}

  /**
   * Whether a failure means the backend itself could not be reached (connection refused or reset,
   * unknown host, connect/read timeout), as opposed to a failure of this one request.
   *
   * @param e the failure (may be {@code null})
   * @return {@code true} for a connectivity failure anywhere in the cause chain
   */
  public static boolean isFailure(final Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof java.net.ConnectException
          || t instanceof java.net.NoRouteToHostException
          || t instanceof java.net.UnknownHostException
          || t instanceof java.net.SocketTimeoutException
          || t instanceof java.net.http.HttpTimeoutException
          || t instanceof java.nio.channels.ClosedChannelException
          || t instanceof dev.langchain4j.exception.TimeoutException) return true;
    }
    return false;
  }
}
