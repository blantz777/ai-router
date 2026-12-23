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
package net.blantz.airouter.art;

/** The art server didn't make the picture; the message is a short reason for logs and metrics. */
class ArtException extends Exception {

  private static final long serialVersionUID = 1L;

  private final String reason;

  /**
   * Creates the exception.
   *
   * @param reason a short reason, such as {@code http_500} or {@code no_image}
   */
  ArtException(final String reason) {
    super(reason);
    this.reason = reason;
  }

  /**
   * Why there is no picture.
   *
   * @return the short reason
   */
  String reason() {
    return reason;
  }
}
