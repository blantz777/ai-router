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
package net.blantz.airouter.jobs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import net.blantz.airouter.jobs.JobSpec.IssueRef;
import org.jspecify.annotations.Nullable;

/**
 * The few Forgejo calls a job tied to an issue needs: is it open, comment on it, add a label. The
 * token is read from its file on each call (never logged); without one, issue jobs can't run.
 */
class IssueClient {

  /** An issue's state. */
  enum State {
    /** Still open: the job runs. */
    OPEN,
    /** Closed: the job is retired. */
    CLOSED
  }

  private static final ObjectMapper JSON = new ObjectMapper();

  private final String baseUrl;
  private final Path tokenFile;
  private final HttpClient http;

  IssueClient(final String baseUrl, final Path tokenFile) {
    this(
        baseUrl, tokenFile, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
  }

  IssueClient(final String baseUrl, final Path tokenFile, final HttpClient http) {
    this.baseUrl = baseUrl.replaceAll("/+$", "");
    this.tokenFile = tokenFile;
    this.http = http;
  }

  /**
   * Whether the issue is open.
   *
   * @param issue the issue
   * @return its state
   * @throws IOException if Forgejo can't be asked (the job then doesn't run this time)
   * @throws InterruptedException if interrupted
   */
  State state(final IssueRef issue) throws IOException, InterruptedException {
    final JsonNode body = JSON.readTree(send("GET", issuePath(issue), null));
    return "closed".equals(body.path("state").asText()) ? State.CLOSED : State.OPEN;
  }

  /**
   * Comments on the issue.
   *
   * @param issue the issue
   * @param markdown the comment
   * @throws IOException if it fails
   * @throws InterruptedException if interrupted
   */
  void comment(final IssueRef issue, final String markdown)
      throws IOException, InterruptedException {
    send("POST", issuePath(issue) + "/comments", Map.of("body", markdown));
  }

  /**
   * Adds an organization label to the issue, by name.
   *
   * @param issue the issue
   * @param label the label's name
   * @throws IOException if it fails
   * @throws InterruptedException if interrupted
   */
  void addLabel(final IssueRef issue, final String label) throws IOException, InterruptedException {
    send("POST", issuePath(issue) + "/labels", Map.of("labels", List.of(label)));
  }

  private static String issuePath(final IssueRef issue) {
    return "/api/v1/repos/" + issue.owner() + "/" + issue.repo() + "/issues/" + issue.number();
  }

  private String send(final String method, final String path, final @Nullable Object body)
      throws IOException, InterruptedException {
    if (!Files.isReadable(tokenFile)) throw new IOException("no Forgejo token at " + tokenFile);
    final String token = Files.readString(tokenFile, StandardCharsets.UTF_8).strip();
    final HttpRequest.Builder req =
        HttpRequest.newBuilder(URI.create(baseUrl + path))
            .timeout(Duration.ofSeconds(30))
            .header("Authorization", "token " + token)
            .header("Accept", "application/json");
    if (body == null) {
      req.GET();
    } else {
      req.header("Content-Type", "application/json")
          .method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }
    final HttpResponse<String> res = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
    if (res.statusCode() / 100 != 2) {
      throw new IOException(method + " " + path + " answered " + res.statusCode());
    }
    return res.body();
  }
}
