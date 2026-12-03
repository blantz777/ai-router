package com.lantz.airouter.registry;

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
