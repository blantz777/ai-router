package com.lantz.airouter.jobs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lantz.airouter.jobs.JobSpec.IssueRef;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

@DisplayName("IssueClient (edges)")
class IssueClientMutationTest {

  private static final IssueRef ISSUE = new IssueRef("ai", "Ai-router", 4);

  @TempDir Path dir;

  @Test
  @DisplayName("a missing token says so")
  void noToken() {
    final IssueClient c = new IssueClient("http://f", dir.resolve("none"), mock(HttpClient.class));
    final IOException e = assertThrows(IOException.class, () -> c.state(ISSUE));
    assertEquals("no Forgejo token at " + dir.resolve("none"), e.getMessage());
  }

  @Test
  @DisplayName("a GET has no body; a POST is JSON")
  @SuppressWarnings("unchecked")
  void bodies() throws Exception {
    Files.writeString(dir.resolve("token"), "t");
    final HttpClient http = mock(HttpClient.class);
    final HttpResponse<String> response = mock(HttpResponse.class);
    when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
        .thenReturn(response);
    when(response.statusCode()).thenReturn(201);
    when(response.body()).thenReturn("{}");
    final IssueClient c = new IssueClient("http://f", dir.resolve("token"), http);
    c.state(ISSUE);
    c.comment(ISSUE, "hi");
    final ArgumentCaptor<HttpRequest> req = ArgumentCaptor.forClass(HttpRequest.class);
    verify(http, times(2)).send(req.capture(), any(HttpResponse.BodyHandler.class));
    final HttpRequest get = req.getAllValues().get(0);
    assertTrue(get.headers().firstValue("Content-Type").isEmpty());
    assertTrue(get.bodyPublisher().isEmpty() || get.bodyPublisher().get().contentLength() == 0);
    assertEquals(
        "application/json",
        req.getAllValues().get(1).headers().firstValue("Content-Type").orElseThrow());
  }
}
