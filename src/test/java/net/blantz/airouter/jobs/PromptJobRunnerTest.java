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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.tool.ToolExecutor;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.blantz.airouter.jobs.JobSpec.Comment;
import net.blantz.airouter.jobs.JobSpec.Input;
import net.blantz.airouter.jobs.JobSpec.Kind;
import net.blantz.airouter.tools.ClusterToolDefinition;
import net.blantz.airouter.tools.FetchPageTool;
import net.blantz.airouter.tools.WebSearchTool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("PromptJobRunner")
class PromptJobRunnerTest {

  private final ChatModel brainiac = mock(ChatModel.class);
  private final FetchPageTool fetchPage = mock(FetchPageTool.class);
  private final WebSearchTool webSearch = mock(WebSearchTool.class);
  private final HttpClient http = mock(HttpClient.class);

  @SuppressWarnings("unchecked")
  private final HttpResponse<String> response = mock(HttpResponse.class);

  private final Map<ToolSpecification, ToolExecutor> llmTools = new LinkedHashMap<>();
  private final List<ClusterToolDefinition> allTools = new ArrayList<>();
  private final List<String> seen = new ArrayList<>();
  private Map<ToolSpecification, ToolExecutor> givenTools;
  private String givenSystem;
  private PromptJobRunner runner;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() throws Exception {
    llmTools.put(ToolSpecification.builder().name("web_search").build(), (req, mem) -> "found");
    llmTools.put(ToolSpecification.builder().name("fix_issue").build(), (req, mem) -> "fixed");
    allTools.add(
        new ClusterToolDefinition("web_search", "d", List.of(), p -> false, (a, k) -> null));
    allTools.add(
        new ClusterToolDefinition("fix_issue", "d", List.of(), p -> false, (a, k) -> null)
            .withConfirmation(true));
    runner =
        new PromptJobRunner(
            Map.of("brainiac", brainiac),
            () -> llmTools,
            () -> allTools,
            fetchPage,
            webSearch,
            http,
            (model, system, tools) -> {
              givenTools = tools;
              givenSystem = system;
              return message -> {
                seen.add(message);
                return "  RESULT: no\nnothing yet  ";
              };
            },
            Duration.ofSeconds(30));
    when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
        .thenReturn(response);
  }

  private static JobSpec job(
      final List<Input> inputs, final List<String> tools, final String system) {
    return new JobSpec(
        "j",
        Kind.PROMPT,
        "0 0 9 * * *",
        ZoneId.of("UTC"),
        true,
        false,
        "brainiac",
        system,
        "Is it back?",
        inputs,
        tools,
        null,
        Comment.CHANGE,
        "");
  }

  @Test
  @DisplayName("fetches inputs fenced as data, gives only the named tools, trims the answer")
  void run() throws Exception {
    when(response.statusCode()).thenReturn(200, 500);
    when(response.body()).thenReturn("{\"version\":\"0.40.17\"}");
    when(fetchPage.fetch("https://r", PromptJobRunner.MAX_INPUT_CHARS))
        .thenReturn("x".repeat(PromptJobRunner.MAX_INPUT_CHARS + 5));
    when(webSearch.search("q")).thenReturn(null);
    final String answer =
        runner.run(
            job(
                List.of(
                    new Input("http", "http://o/api/version"),
                    new Input("http", "http://o/bad"),
                    new Input("fetch", "https://r"),
                    new Input("search", "q")),
                List.of("web_search"),
                ""));
    assertEquals("RESULT: no\nnothing yet", answer);
    final String msg = seen.get(0);
    assertTrue(
        msg.startsWith(
            "Is it back?\n\n<<<input http http://o/api/version\n{\"version\":\"0.40.17\"}\ninput>>>"));
    assertTrue(msg.contains("(the request answered HTTP 500)"));
    assertTrue(msg.contains("[cut]"));
    assertTrue(msg.contains("<<<input search q\n\ninput>>>"));
    assertEquals(
        List.of("web_search"), givenTools.keySet().stream().map(ToolSpecification::name).toList());
    assertEquals(PromptJobRunner.DEFAULT_SYSTEM, givenSystem);
    assertEquals(
        List.of("fetch https://r: 12005 characters, cut to fit 12000"), runner.cutInputs("j"));
  }

  @Test
  @DisplayName("a run whose inputs all fit reports none cut, and replaces the last run's report")
  void cutInputsAreOfTheLatestRun() throws Exception {
    assertEquals(List.of(), runner.cutInputs("j"));
    when(fetchPage.fetch("https://r", 2_000)).thenReturn("y".repeat(2_001), "y".repeat(2_000));
    final JobSpec job = job(List.of(new Input("fetch", "https://r", 2_000)), List.of(), "");
    runner.run(job);
    assertEquals(
        List.of("fetch https://r: 2001 characters, cut to fit 2000"), runner.cutInputs("j"));
    assertTrue(seen.get(0).contains("y".repeat(2_000) + "\n[cut]\ninput>>>"));
    runner.run(job);
    assertEquals(List.of(), runner.cutInputs("j"));
    assertEquals(List.of(), runner.cutInputs("another"));
  }

  @Test
  @DisplayName("a page that fetch_page cut is given as it is and reported")
  void aTruncatedPageIsReported() throws Exception {
    final String page = "p".repeat(3_000) + FetchPageTool.TRUNCATED;
    when(fetchPage.fetch("https://r", 3_000)).thenReturn(page);
    when(fetchPage.fetch("https://n", PromptJobRunner.MAX_INPUT_CHARS)).thenReturn(null);
    when(webSearch.search("q")).thenReturn("found" + FetchPageTool.TRUNCATED);
    runner.run(
        job(
            List.of(
                new Input("fetch", "https://r", 3_000),
                new Input("fetch", "https://n"),
                new Input("search", "q")),
            List.of(),
            ""));
    assertTrue(seen.get(0).contains("\n" + page + "\ninput>>>"));
    assertTrue(seen.get(0).contains("<<<input fetch https://n\n\ninput>>>"));
    assertEquals(List.of("fetch https://r: the page is longer than 3000"), runner.cutInputs("j"));
  }

  @Test
  @DisplayName("a long JSON input keeps every item's name and date, and its own limit applies")
  void aLongJsonInputIsTrimmedNotCut() throws Exception {
    when(response.statusCode()).thenReturn(200);
    final StringBuilder json = new StringBuilder("[");
    for (int i = 1; i <= 3; i++) {
      json.append(i == 1 ? "" : ",")
          .append("{\"tag_name\":\"v")
          .append(i)
          .append("\",\"assets\":[\"")
          .append("a".repeat(3_000))
          .append("\"],\"body\":\"")
          .append("n".repeat(2_000))
          .append("\"}");
    }
    when(response.body()).thenReturn(json.append(']').toString());
    runner.run(job(List.of(new Input("http", "http://o/releases", 4_000)), List.of(), ""));
    final String msg = seen.get(0);
    assertTrue(msg.contains("\"tag_name\":\"v1\""));
    assertTrue(msg.contains("\"tag_name\":\"v3\""));
    assertFalse(msg.contains("assets"));
    assertTrue(msg.contains(" … [cut "));
    assertEquals(1, runner.cutInputs("j").size());
    assertTrue(runner.cutInputs("j").get(0).endsWith(" characters, cut to fit 4000"));
  }

  @Test
  @DisplayName("an input of exactly the most characters kept reaches the model whole")
  void anInputOfExactlyTheLimitIsNotCut() throws Exception {
    when(fetchPage.fetch("https://r", PromptJobRunner.MAX_INPUT_CHARS))
        .thenReturn("x".repeat(PromptJobRunner.MAX_INPUT_CHARS));
    runner.run(job(List.of(new Input("fetch", "https://r")), List.of(), ""));
    assertFalse(seen.get(0).contains("[cut]"));
    assertTrue(seen.get(0).contains("x".repeat(PromptJobRunner.MAX_INPUT_CHARS)));
  }

  @Test
  @DisplayName("a failed request becomes a note; the job's own system message is used")
  @SuppressWarnings("unchecked")
  void failedRequest() throws Exception {
    when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
        .thenThrow(new IOException("refused"));
    runner.run(
        job(
            List.of(new Input("http", "http://o/v"), new Input("http", "not a url")),
            List.of(),
            "Be terse."));
    assertTrue(seen.get(0).contains("(the request failed: refused)"));
    assertTrue(seen.get(0).contains("(the request failed: "));
    assertEquals("Be terse.", givenSystem);
    assertTrue(givenTools.isEmpty());
  }

  @Test
  @DisplayName("check refuses unknown tools and tools that need confirmation")
  void check() {
    // web_search is a known read-only tool; that fix_issue beside it needs a person is no problem.
    assertNull(runner.check(job(List.of(), List.of("web_search"), "")));
    assertTrue(runner.check(job(List.of(), List.of("nope"), "")).contains("not a tool"));
    assertTrue(runner.check(job(List.of(), List.of("fix_issue"), "")).contains("read-only"));
    assertThrows(
        IllegalStateException.class, () -> runner.run(job(List.of(), List.of("fix_issue"), "")));
  }

  @Test
  @DisplayName("a null answer is empty")
  void nullAnswer() throws Exception {
    final PromptJobRunner r =
        new PromptJobRunner(
            Map.of("brainiac", brainiac),
            () -> llmTools,
            () -> allTools,
            fetchPage,
            webSearch,
            http,
            (m, s, t) -> message -> null,
            Duration.ofSeconds(30));
    assertEquals("", r.run(job(List.of(), List.of(), "")));
  }

  @Test
  @DisplayName(
      "the LangChain4j agent calls the model with the system message, with and without tools")
  void langchain4j() {
    when(brainiac.chat(any(ChatRequest.class)))
        .thenReturn(ChatResponse.builder().aiMessage(AiMessage.from("answer")).build());
    final PromptJobRunner.Agent plain =
        PromptJobRunner.langchain4j(3).create(brainiac, "sys", Map.of());
    assertEquals("answer", plain.run("hi"));
    final PromptJobRunner.Agent withTools =
        PromptJobRunner.langchain4j(3)
            .create(
                brainiac,
                "sys",
                Map.of(
                    ToolSpecification.builder().name("web_search").description("d").build(),
                    (req, mem) -> "r"));
    assertNotNull(withTools);
    assertEquals("answer", withTools.run("hi"));
  }

  private PromptJobRunner runnerWith(
      final PromptJobRunner.AgentFactory agents, final Duration timeout) {
    return new PromptJobRunner(
        Map.of("brainiac", brainiac),
        () -> llmTools,
        () -> allTools,
        fetchPage,
        webSearch,
        http,
        agents,
        timeout);
  }

  @Test
  @DisplayName("a model that takes longer than the run's limit fails the run and is interrupted")
  void timesOut() throws Exception {
    final CountDownLatch interrupted = new CountDownLatch(1);
    final PromptJobRunner r =
        runnerWith(
            (m, s, t) ->
                message -> {
                  try {
                    Thread.sleep(60_000);
                  } catch (InterruptedException e) {
                    interrupted.countDown();
                  }
                  return "late";
                },
            Duration.ofMillis(50));

    final IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> r.run(job(List.of(), List.of(), "")));

    assertEquals("j: stopped, the model's part ran longer than 0 s", e.getMessage());
    assertTrue(interrupted.await(5, TimeUnit.SECONDS), "the model's thread was interrupted");
  }

  @Test
  @DisplayName("the model's own failure reaches the caller as it was thrown")
  void modelFailure() {
    final IllegalArgumentException thrown = new IllegalArgumentException("over the window");
    final PromptJobRunner r =
        runnerWith(
            (m, s, t) ->
                message -> {
                  throw thrown;
                },
            Duration.ofSeconds(30));

    assertEquals(
        thrown,
        assertThrows(IllegalArgumentException.class, () -> r.run(job(List.of(), List.of(), ""))));
  }

  @Test
  @DisplayName("the model's part runs on a daemon thread named for the job")
  void modelThread() throws Exception {
    final java.util.concurrent.atomic.AtomicReference<Thread> ran =
        new java.util.concurrent.atomic.AtomicReference<>();
    final PromptJobRunner r =
        runnerWith(
            (m, s, t) ->
                message -> {
                  ran.set(Thread.currentThread());
                  return "done";
                },
            Duration.ofSeconds(30));
    final JobSpec job = job(List.of(), List.of(), "");

    assertEquals("done", r.run(job));

    // A daemon, so a model that never answers can't keep the router from stopping.
    assertTrue(ran.get().isDaemon());
    assertEquals("job-" + job.name() + "-model", ran.get().getName());
  }

  @Test
  @DisplayName("an error that is not a runtime exception is wrapped")
  void modelError() {
    final PromptJobRunner r =
        runnerWith(
            (m, s, t) ->
                message -> {
                  throw new LinkageError("broken");
                },
            Duration.ofSeconds(30));

    final IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> r.run(job(List.of(), List.of(), "")));

    assertTrue(e.getCause().getCause() instanceof LinkageError);
  }

  @Test
  @DisplayName("a model that keeps calling tools is stopped at the round limit")
  void toolRoundLimit() {
    final AtomicInteger calls = new AtomicInteger();
    when(brainiac.chat(any(ChatRequest.class)))
        .thenAnswer(
            inv -> {
              calls.incrementAndGet();
              return ChatResponse.builder()
                  .aiMessage(
                      AiMessage.from(
                          ToolExecutionRequest.builder()
                              .id("c" + calls.get())
                              .name("web_search")
                              .arguments("{}")
                              .build()))
                  .build();
            });
    final PromptJobRunner.Agent agent =
        PromptJobRunner.langchain4j(3)
            .create(
                brainiac,
                "sys",
                Map.of(
                    ToolSpecification.builder().name("web_search").description("d").build(),
                    (req, mem) -> "r"));

    assertThrows(RuntimeException.class, () -> agent.run("hi"));
    assertTrue(calls.get() >= 3 && calls.get() <= 5, "stopped after " + calls.get() + " calls");
  }
}
