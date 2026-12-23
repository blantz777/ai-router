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
package net.blantz.airouter.gate;

import java.util.Locale;

/**
 * Where a request waits in a node's line, highest first. Within a priority, first come, first
 * served; a request waiting longer than {@code cluster.gate.starvation-after} counts as {@link
 * #INTERACTIVE}.
 */
public enum Priority {
  /** Chat from Spock, Claude Code and every other client of the router's chat APIs. */
  INTERACTIVE,

  /** Vision requests (Recipe Helper, the vision route). */
  VISION,

  /** git-agent, autocomplete and other work nobody is watching. */
  BACKGROUND;

  /**
   * The header a pass-through client sets: {@code interactive}, {@code vision}, {@code background}.
   */
  public static final String HEADER = "X-Cluster-Priority";

  /**
   * Parses a header value; anything unknown or missing is {@link #INTERACTIVE}.
   *
   * @param value the header value, or {@code null}
   * @return the priority
   */
  public static Priority fromHeader(final String value) {
    if (value != null) {
      for (final Priority p : values()) {
        if (p.name().equals(value.strip().toUpperCase(Locale.ROOT))) return p;
      }
    }
    return INTERACTIVE;
  }

  /**
   * The lower-case name used in metric tags and JSON.
   *
   * @return e.g. {@code background}
   */
  public String tag() {
    return name().toLowerCase(Locale.ROOT);
  }
}
