package com.lantz.airouter.jobs;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.lantz.airouter.jobs.JobSpec.Comment;
import com.lantz.airouter.jobs.JobSpec.Input;
import com.lantz.airouter.jobs.JobSpec.Kind;
import com.lantz.airouter.tools.ClusterToolDefinition;
import com.lantz.airouter.tools.FetchPageTool;
import com.lantz.airouter.tools.WebSearchTool;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.tool.ToolExecutor;
import java.net.http.HttpClient;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("PromptJobRunner (edges)")
class PromptJobRunnerMutationTest {

  private final FetchPageTool fetchPage = mock(FetchPageTool.class);
  private final List<String> seen = new ArrayList<>();
  private final Map<ToolSpecification, ToolExecutor> llmTools = new LinkedHashMap<>();
  private final List<ClusterToolDefinition> allTools = new ArrayList<>();
  private final PromptJobRunner runner =
      new PromptJobRunner(
          Map.of("brainiac", mock(ChatModel.class)),
          () -> llmTools,
          () -> allTools,
          fetchPage,
          mock(WebSearchTool.class),
          mock(HttpClient.class),
          (model, system, tools) ->
              message -> {
                seen.add(message);
                return "ok";
              });

  private static JobSpec job(final List<Input> inputs, final List<String> tools) {
    return new JobSpec(
        "j",
        Kind.PROMPT,
        "0 0 9 * * *",
        ZoneId.of("UTC"),
        true,
        false,
        "brainiac",
        "",
        "p",
        inputs,
        tools,
        null,
        Comment.CHANGE,
        "");
  }

  @Test
  @DisplayName("a read-only tool passes even when another tool needs confirmation")
  void readOnlyTool() {
    llmTools.put(ToolSpecification.builder().name("web_search").build(), mock(ToolExecutor.class));
    allTools.add(
        new ClusterToolDefinition("web_search", "d", List.of(), p -> false, (a, k) -> null));
    allTools.add(
        new ClusterToolDefinition("fix_issue", "d", List.of(), p -> false, (a, k) -> null)
            .withConfirmation(true));
    assertNull(runner.check(job(List.of(), List.of("web_search"))));
  }

  @Test
  @DisplayName("an input of exactly the maximum is not cut")
  void exactMax() throws Exception {
    when(fetchPage.fetch("https://r")).thenReturn("x".repeat(PromptJobRunner.MAX_INPUT_CHARS));
    runner.run(job(List.of(new Input("fetch", "https://r")), List.of()));
    assertFalse(seen.get(0).contains("[cut]"));
    assertTrue(seen.get(0).contains("x".repeat(PromptJobRunner.MAX_INPUT_CHARS)));
  }
}
