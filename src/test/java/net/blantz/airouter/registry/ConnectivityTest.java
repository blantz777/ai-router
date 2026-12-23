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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.ClosedChannelException;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Connectivity")
class ConnectivityTest {

  @Test
  @DisplayName("each kind of unreachable backend is a connectivity failure, also as a cause")
  void failures() {
    for (final Throwable t :
        List.of(
            new ConnectException("refused"),
            new NoRouteToHostException("no route"),
            new UnknownHostException("nope"),
            new SocketTimeoutException("slow"),
            new HttpTimeoutException("slow"),
            new ClosedChannelException(),
            new dev.langchain4j.exception.TimeoutException("slow"))) {
      assertTrue(Connectivity.isFailure(t), t.toString());
      assertTrue(
          Connectivity.isFailure(new RuntimeException("wrapped", new IOException("io", t))),
          "cause of " + t);
    }
  }

  @Test
  @DisplayName("other failures, and none, are not")
  void notFailures() {
    assertFalse(Connectivity.isFailure(null));
    assertFalse(Connectivity.isFailure(new IOException("bad request")));
    assertFalse(Connectivity.isFailure(new RuntimeException("x", new IllegalStateException("y"))));
  }
}
