package com.lantz.airouter.utils;

import static com.lantz.airouter.utils.ClusterMcpTools.textContent;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.lantz.airouter.config.LocalConfig;
import com.lantz.airouter.config.ToolConfig;
import com.lantz.airouter.memory.SessionMemoryStore;
import com.lantz.airouter.skills.SkillRegistry;
import com.lantz.airouter.tools.ClusterToolDefinition;
import com.lantz.airouter.tools.RouterTool;
import com.lantz.mcp.api.ToolDefinition;
import com.lantz.mcp.api.ToolExecutor;
import com.lantz.mcp.api.ToolParameter;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.UserMessage;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ClusterMcpToolsMutationTest {

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final LocalConfig localConfig = mock(LocalConfig.class);

  @BeforeEach
  void setUp() {
    Metrics.globalRegistry.clear();
    Metrics.addRegistry(registry);
    when(localConfig.allToolDefinitions()).thenReturn(List.of());
  }

  @AfterEach
  void tearDown() {
    Metrics.removeRegistry(registry);
    ProgressContext.clear();
  }

  private static RouterTool tool(final String name, final ToolMode mode, final ToolExecutor exec) {
    return new RouterTool() {
      @Override
      public String name() {
        return name;
      }

      @Override
      public String description() {
        return name + " d";
      }

      @Override
      public Predicate<String> matcher() {
        return p -> false;
      }

      @Override
      public List<ToolParameter> parameters() {
        return List.of(new ToolParameter("url", "u"));
      }

      @Override
      public ToolExecutor executor() {
        return exec;
      }

      @Override
      public ToolMode usage() {
        return mode;
      }
    };
  }

  private static RouterTool tool(final String name, final ToolMode mode) {
    return tool(name, mode, (a, k) -> textContent(name + " ran"));
  }

  private static ToolConfig usageConfig(final ToolMode mode) {
    return new ToolConfig() {
      @Override
      public List<ClusterToolDefinition> filterTools(final List<ClusterToolDefinition> tools) {
        return tools.stream().map(t -> t.withUsage(mode)).collect(Collectors.toList());
      }
    };
  }

  private static List<String> names(final ClusterMcpTools tools) {
    return tools.toolDefinitions().stream().map(ToolDefinition::name).toList();
  }

  private static List<String> llmNames(final ClusterMcpTools tools) {
    return tools.llmTools().keySet().stream().map(ToolSpecification::name).toList();
  }

  @Test
  void routerToolsAreSplitByUsage() {
    ClusterMcpTools tools =
        new ClusterMcpTools(
            List.of(
                tool("t_mcp", ToolMode.MCP),
                tool("t_llm", ToolMode.LLM),
                tool("t_both", ToolMode.BOTH),
                tool("t_none", ToolMode.NONE)),
            new SkillRegistry("no-skills"),
            localConfig,
            new ToolConfig());
    assertThat(names(tools)).containsExactly("t_mcp", "t_both");
    assertThat(llmNames(tools)).containsExactlyInAnyOrder("t_llm", "t_both");
  }

  @Test
  void externalMcpToolIsOnlyInToolDefinitions() {
    when(localConfig.allToolDefinitions())
        .thenReturn(List.of(ToolDefinition.of("ext", "d", List.of(), p -> false, (a, k) -> null)));
    ClusterMcpTools tools =
        new ClusterMcpTools(
            List.of(), new SkillRegistry("no-skills"), localConfig, usageConfig(ToolMode.MCP));
    assertThat(names(tools)).containsExactly("ext");
    assertThat(llmNames(tools)).isEmpty();
  }

  @Test
  void externalNoneToolIsNowhere() {
    when(localConfig.allToolDefinitions())
        .thenReturn(List.of(ToolDefinition.of("ext", "d", List.of(), p -> false, (a, k) -> null)));
    ClusterMcpTools tools =
        new ClusterMcpTools(
            List.of(), new SkillRegistry("no-skills"), localConfig, usageConfig(ToolMode.NONE));
    assertThat(names(tools)).isEmpty();
    assertThat(llmNames(tools)).isEmpty();
  }

  @Test
  void activateSkillMatcherRejectsNull() {
    ClusterMcpTools tools =
        new ClusterMcpTools(
            List.of(), new SkillRegistry("skills-fixtures"), localConfig, new ToolConfig());
    ToolDefinition activate =
        tools.toolDefinitions().stream()
            .filter(t -> t.name().equals("activate_skill"))
            .findFirst()
            .orElseThrow();
    assertThat(activate.matcher().test(null)).isFalse();
    assertThat(activate.matcher().test("a SKILL please")).isTrue();
  }

  @Test
  void serverOfReportsSource() {
    when(localConfig.allToolDefinitions())
        .thenReturn(
            List.of(
                ToolDefinition.of("ext", "d", List.of(), p -> false, (a, k) -> null, "remote")));
    ClusterMcpTools tools =
        new ClusterMcpTools(
            List.of(tool("mine", ToolMode.MCP)),
            new SkillRegistry("no-skills"),
            localConfig,
            new ToolConfig());
    assertThat(tools.serverOf("mine")).isEqualTo("internal");
    assertThat(tools.serverOf("ext")).isEqualTo("remote");
    assertThat(tools.serverOf("nope")).isNull();
  }

  @Test
  void dispatchInstallsSinkAndRecordsMetrics() throws Exception {
    ProgressContext.clear();
    AtomicBoolean sinkDuringRun = new AtomicBoolean();
    ClusterMcpTools tools =
        new ClusterMcpTools(
            List.of(
                tool(
                    "probe",
                    ToolMode.MCP,
                    (a, k) -> {
                      sinkDuringRun.set(ProgressContext.isSet());
                      return textContent("ok");
                    })),
            new SkillRegistry("no-skills"),
            localConfig,
            new ToolConfig());
    tools.dispatchToolCall("probe", JsonNodeFactory.instance.objectNode(), "m");
    assertThat(sinkDuringRun).isTrue();
    assertThat(ProgressContext.isSet()).isFalse();
    assertThat(
            registry
                .find("router.tool.calls")
                .tags("tool", "probe", "server", "internal", "outcome", "ok")
                .counter()
                .count())
        .isEqualTo(1);
    assertThat(
            registry
                .find("router.tool.duration")
                .tag("tool", "probe")
                .timer()
                .totalTime(TimeUnit.SECONDS))
        .isLessThan(60);
  }

  @Test
  void buildPromptMessageFallsBackToDefault() {
    ToolDefinition ext = ToolDefinition.of("ext", "d", List.of(), p -> false, (a, k) -> null);
    when(localConfig.buildPromptMessage(any(), any())).thenReturn(null);
    ClusterMcpTools tools =
        new ClusterMcpTools(
            List.of(), new SkillRegistry("no-skills"), localConfig, new ToolConfig());
    assertThat(tools.buildPromptMessage(ext, JsonNodeFactory.instance.objectNode())).isNotNull();
  }

  @Test
  void llmFetchUsesTheSessionsConversation() {
    AtomicBoolean ran = new AtomicBoolean();
    ClusterMcpTools tools =
        new ClusterMcpTools(
            List.of(
                tool(
                    "fetch_page",
                    ToolMode.LLM,
                    (a, k) -> {
                      ran.set(true);
                      return textContent("page");
                    })),
            new SkillRegistry("no-skills"),
            localConfig,
            new ToolConfig());
    SessionMemoryStore memory = mock(SessionMemoryStore.class);
    when(memory.getMessages("s1"))
        .thenReturn(List.of(UserMessage.from("read https://x.example/page")));
    ToolExecutionRequest request =
        ToolExecutionRequest.builder()
            .name("fetch_page")
            .arguments("{\"url\":\"https://x.example/page\"}")
            .build();
    String withoutMemory = tools.llmTools().values().iterator().next().execute(request, "s1");
    assertThat(withoutMemory).contains("nowhere to hold");
    assertThat(ran).isFalse();
    tools.setSessionMemory(memory);
    String withMemory = tools.llmTools().values().iterator().next().execute(request, "s1");
    assertThat(withMemory).contains("page");
    assertThat(ran).isTrue();
  }
}
