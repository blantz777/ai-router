package com.lantz.airouter.jobs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lantz.airouter.jobs.JobSpec.IssueRef;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

@DisplayName("IssueClient")
class IssueClientTest {

  private static final IssueRef ISSUE = new IssueRef("ai", "Ai-router", 4);

  @TempDir Path dir;
  private final HttpClient http = mock(HttpClient.class);

  @SuppressWarnings("unchecked")
  private final HttpResponse<String> response = mock(HttpResponse.class);

  private IssueClient client;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() throws Exception {
    Files.writeString(dir.resolve("token"), "secret\n");
    client = new IssueClient("http://forgejo:3000/", dir.resolve("token"), http);
    when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
        .thenReturn(response);
    when(response.statusCode()).thenReturn(200);
  }

  @Test
  @DisplayName("state reads open or closed, with the token")
  @SuppressWarnings("unchecked")
  void state() throws Exception {
    when(response.body()).thenReturn("{\"state\":\"open\"}", "{\"state\":\"closed\"}");
    assertEquals(IssueClient.State.OPEN, client.state(ISSUE));
    assertEquals(IssueClient.State.CLOSED, client.state(ISSUE));
    final ArgumentCaptor<HttpRequest> req = ArgumentCaptor.forClass(HttpRequest.class);
    verify(http, org.mockito.Mockito.times(2))
        .send(req.capture(), any(HttpResponse.BodyHandler.class));
    assertEquals(
        "http://forgejo:3000/api/v1/repos/ai/Ai-router/issues/4", req.getValue().uri().toString());
    assertEquals(
        "token secret", req.getValue().headers().firstValue("Authorization").orElseThrow());
    assertEquals("GET", req.getValue().method());
  }

  @Test
  @DisplayName("comment and addLabel POST to the issue")
  @SuppressWarnings("unchecked")
  void writes() throws Exception {
    when(response.body()).thenReturn("{}");
    client.comment(ISSUE, "hi");
    client.addLabel(ISSUE, "needs-you");
    final ArgumentCaptor<HttpRequest> req = ArgumentCaptor.forClass(HttpRequest.class);
    verify(http, org.mockito.Mockito.times(2))
        .send(req.capture(), any(HttpResponse.BodyHandler.class));
    assertTrue(req.getAllValues().get(0).uri().toString().endsWith("/issues/4/comments"));
    assertTrue(req.getAllValues().get(1).uri().toString().endsWith("/issues/4/labels"));
    assertEquals("POST", req.getAllValues().get(1).method());
  }

  @Test
  @DisplayName("an error status or a missing token is an IOException")
  @SuppressWarnings("unchecked")
  void failures() throws Exception {
    when(response.statusCode()).thenReturn(404);
    assertThrows(IOException.class, () -> client.state(ISSUE));
    final IssueClient noToken = new IssueClient("http://f", dir.resolve("none"), http);
    assertThrows(IOException.class, () -> noToken.comment(ISSUE, "x"));
    verify(http, org.mockito.Mockito.times(1))
        .send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
  }

  @Test
  @DisplayName("the two-argument constructor builds its own client")
  void ownClient() {
    final IssueClient c = new IssueClient("http://f", dir.resolve("none"));
    assertThrows(IOException.class, () -> c.state(ISSUE));
    verify(http, never()).sendAsync(any(), any());
  }
}
