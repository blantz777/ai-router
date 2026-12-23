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
package net.blantz.airouter;

/** Network constants for tests that run a local HTTP stub (WireMock). */
public final class TestNet {

  /**
   * The address every WireMock stub binds to and every client under test connects to.
   *
   * <p>Not {@code localhost} with WireMock's default wildcard bind: on macOS a wildcard bind
   * succeeds on a port another process already holds on 127.0.0.1 (e.g. a Gradle worker's messaging
   * socket during a parallel build), and connections to {@code localhost:<port>} then reach that
   * process instead of the stub. That made {@code WebSearchToolTest} fail intermittently with the
   * "search temporarily unavailable" fallback. Binding the stub to 127.0.0.1 makes the kernel
   * refuse such a port, so {@code dynamicPort()} only hands out a port that is really free.
   */
  public static final String LOOPBACK = "127.0.0.1";

  private TestNet() {}
}
