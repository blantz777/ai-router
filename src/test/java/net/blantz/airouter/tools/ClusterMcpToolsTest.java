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
package net.blantz.airouter.tools;

import static net.blantz.airouter.tools.ClusterMcpTools.arg;
import static net.blantz.airouter.tools.ClusterMcpTools.textContent;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.UserMessage;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import net.blantz.airouter.config.LocalConfig;
import net.blantz.airouter.config.LogCapture;
import net.blantz.airouter.memory.SessionMemoryStore;
import net.blantz.airouter.skills.SkillRegistry;
import net.blantz.airouter.utils.ProgressContext;
import net.blantz.airouter.utils.ToolMode;
import net.blantz.mcp.api.ToolDefinition;
import net.blantz.mcp.api.ToolExecutor;
import net.blantz.mcp.api.ToolParameter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
@DisplayName("ClusterMcpTools")
class ClusterMcpToolsTest {

  /** A base path with no skills on the classpath (the bundled {@code skills/} has some). */
  private static final String NO_SKILLS = "no-skills";

  @Mock private GenerateImageTool generateImageTool;
  @Mock private WebSearchTool webSearchTool;
  @Mock private LocalConfig localConfig;

  private final SkillRegistry emptyRegistry = new SkillRegistry(NO_SKILLS);
  private final ToolConfig toolConfig = new ToolConfig();
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

  private ClusterMcpTools mcpTools;

  @AfterEach
  void tearDown() {
    Metrics.removeRegistry(registry);
    ProgressContext.clear();
  }

  /** A router tool of the given usage that answers "<name> ran" unless told what to do. */
  private static RouterTool tool(final String name, final ToolMode mode) {
    return tool(name, mode, (args, key) -> textContent(name + " ran"));
  }

  private static RouterTool tool(final String name, final ToolMode mode, final ToolExecutor run) {
    return new RouterTool() {
      @Override
      public String name() {
        return name;
      }

      @Override
      public String description() {
        return name + " description";
      }

      @Override
      public Predicate<String> matcher() {
        return p -> false;
      }

      @Override
      public List<ToolParameter> parameters() {
        return List.of(new ToolParameter("url", "a URL"));
      }

      @Override
      public ToolExecutor executor() {
        return run;
      }

      @Override
      public ToolMode usage() {
        return mode;
      }
    };
  }

  /** A configuration that gives every external tool one usage. */
  private static ToolConfig externalToolsAre(final ToolMode mode) {
    return new ToolConfig() {
      @Override
      public List<ClusterToolDefinition> filterTools(final List<ClusterToolDefinition> tools) {
        return tools.stream().map(t -> t.withUsage(mode)).toList();
      }
    };
  }

  private static List<String> mcpNames(final ClusterMcpTools tools) {
    return tools.toolDefinitions().stream().map(ToolDefinition::name).toList();
  }

  private static List<String> llmNames(final ClusterMcpTools tools) {
    return tools.llmTools().keySet().stream().map(ToolSpecification::name).sorted().toList();
  }

  @BeforeEach
  // The executor lambdas delegate to the mocks when a tool runs; they are not stubbing calls.
  @SuppressWarnings("DirectInvocationOnMock")
  void setUp() {
    Metrics.globalRegistry.clear();
    Metrics.addRegistry(registry);
    when(localConfig.allToolDefinitions()).thenReturn(List.of());

    stubRouterTool(
        generateImageTool,
        "generate_image",
        List.of(new ToolParameter("prompt", "image prompt")),
        GenerateImageTool::isImageRequest,
        (args, key) -> generateImageTool.generateImageContent(arg(args, "prompt"), null, null));

    stubRouterTool(
        webSearchTool,
        "web_search",
        List.of(new ToolParameter("query", "search query")),
        WebSearchTool::isWebSearchRequest,
        (args, key) -> textContent(webSearchTool.search(arg(args, "query"))));

    mcpTools =
        new ClusterMcpTools(
            List.of(generateImageTool, webSearchTool), emptyRegistry, localConfig, toolConfig);
    ReflectionTestUtils.setField(mcpTools, "mcpServerName", "private-cluster");
    ReflectionTestUtils.setField(mcpTools, "mcpServerVersion", "1.0.0");
  }

  private static void stubRouterTool(
      RouterTool mock,
      String name,
      List<ToolParameter> params,
      java.util.function.Predicate<String> matcher,
      ToolExecutor executor) {
    when(mock.name()).thenReturn(name);
    when(mock.description()).thenReturn(name + " description");
    when(mock.parameters()).thenReturn(params);
    when(mock.matcher()).thenReturn(matcher);
    when(mock.executor()).thenReturn(executor);
    doCallRealMethod().when(mock).toClusterToolDefinition();
    doCallRealMethod().when(mock).needsNarration();
    doCallRealMethod().when(mock).usage();
    doCallRealMethod().when(mock).source();
  }

  @Test
  @DisplayName(
      "toolDefinitions returns 1 internal tool when no external tools (web_search is LLM-only)")
  void toolDefinitions() {
    List<ToolDefinition> tools = mcpTools.toolDefinitions();
    assertEquals(2, tools.size());
  }

  @Test
  @DisplayName("mcpServerName returns configured name")
  void mcpServerName() {
    assertEquals("private-cluster", mcpTools.mcpServerName());
  }

  @Test
  @DisplayName("mcpServerVersion returns configured version")
  void mcpServerVersion() {
    assertEquals("1.0.0", mcpTools.mcpServerVersion());
  }

  @Test
  @DisplayName("buildPromptMessage delegates to localConfig for external tools")
  void buildPromptMessageExternal() {
    ToolDefinition extTool =
        ToolDefinition.of("external_tool", "desc", List.of(), p -> false, (args, key) -> null);
    when(localConfig.allToolDefinitions()).thenReturn(List.of(extTool));
    mcpTools =
        new ClusterMcpTools(
            List.of(generateImageTool, webSearchTool), emptyRegistry, localConfig, toolConfig);
    ReflectionTestUtils.setField(mcpTools, "mcpServerName", "private-cluster");
    ReflectionTestUtils.setField(mcpTools, "mcpServerVersion", "1.0.0");
    when(localConfig.buildPromptMessage(any(), any())).thenReturn("external prompt");
    String result = mcpTools.buildPromptMessage(extTool, null);
    assertEquals("external prompt", result);
  }

  @Test
  @DisplayName("refresh picks up external tools that appeared after construction")
  void refreshAddsLateTools() {
    final ToolDefinition late =
        ToolDefinition.of("git_ls_tree", "desc", List.of(), p -> false, (args, key) -> null);
    assertTrue(mcpTools.toolDefinitions().stream().noneMatch(t -> t.name().equals("git_ls_tree")));
    when(localConfig.allToolDefinitions()).thenReturn(List.of(late));
    mcpTools.refresh();
    assertTrue(mcpTools.toolDefinitions().stream().anyMatch(t -> t.name().equals("git_ls_tree")));
    assertTrue(mcpTools.getToolInfo().toString().contains("git_ls_tree"));
  }

  @Test
  @DisplayName("buildPromptMessage for internal generate_image tool")
  void buildPromptMessageInternal() {
    ObjectNode args = new ObjectMapper().createObjectNode().put("prompt", "a cat");
    ToolDefinition generateImage =
        mcpTools.toolDefinitions().stream()
            .filter(t -> t.name().equals("generate_image"))
            .findFirst()
            .orElseThrow();
    String result = mcpTools.buildPromptMessage(generateImage, args);
    assertTrue(result.contains("a cat"));
  }

  @Test
  @DisplayName("buildPromptMessage external tool falls back to super when localConfig returns null")
  void buildPromptMessageExternalFallback() {
    ToolDefinition extTool =
        ToolDefinition.of("unknown_tool", "desc", List.of(), p -> false, (args, key) -> null);
    when(localConfig.allToolDefinitions()).thenReturn(List.of(extTool));
    mcpTools =
        new ClusterMcpTools(
            List.of(generateImageTool, webSearchTool), emptyRegistry, localConfig, toolConfig);
    ReflectionTestUtils.setField(mcpTools, "mcpServerName", "private-cluster");
    ReflectionTestUtils.setField(mcpTools, "mcpServerVersion", "1.0.0");
    when(localConfig.buildPromptMessage(any(), any())).thenReturn(null);
    assertNotNull(mcpTools.buildPromptMessage(extTool, new ObjectMapper().createObjectNode()));
  }

  @Test
  @DisplayName("generate_image execute lambda: delegates to generateImageTool.generateImageContent")
  void generateImageExecuteWithFile() throws Exception {
    ArrayNode fakeContent =
        new ObjectMapper()
            .createArrayNode()
            .add(new ObjectMapper().createObjectNode().put("type", "text").put("text", "done"))
            .add(
                new ObjectMapper()
                    .createObjectNode()
                    .put("type", "image")
                    .put("data", "abc")
                    .put("mimeType", "image/png"));
    when(generateImageTool.generateImageContent(any(), any(), any())).thenReturn(fakeContent);
    ToolDefinition tool =
        mcpTools.toolDefinitions().stream()
            .filter(t -> t.name().equals("generate_image"))
            .findFirst()
            .orElseThrow();
    ObjectNode args = new ObjectMapper().createObjectNode().put("prompt", "test image");
    ArrayNode result = tool.executeTool(args, "sess_img");
    assertAll(
        () -> assertNotNull(result),
        () -> assertTrue(result.size() >= 2),
        () -> verify(generateImageTool).generateImageContent("test image", null, null));
  }

  @Test
  @DisplayName("arg throws when required argument is missing")
  void argMissingThrows() {
    ToolDefinition tool =
        mcpTools.toolDefinitions().stream()
            .filter(t -> t.name().equals("generate_image"))
            .findFirst()
            .orElseThrow();
    ObjectNode args = new ObjectMapper().createObjectNode();
    assertThrows(Exception.class, () -> tool.executeTool(args, "sess1"));
  }

  @Test
  @DisplayName("generate_image execute lambda calls generateImageTool.generateImageContent")
  void generateImageExecute() throws Exception {
    ArrayNode fakeContent =
        new ObjectMapper()
            .createArrayNode()
            .add(new ObjectMapper().createObjectNode().put("type", "text").put("text", "done"));
    when(generateImageTool.generateImageContent(any(), any(), any())).thenReturn(fakeContent);
    ToolDefinition tool =
        mcpTools.toolDefinitions().stream()
            .filter(t -> t.name().equals("generate_image"))
            .findFirst()
            .orElseThrow();
    ObjectNode args = new ObjectMapper().createObjectNode().put("prompt", "a sunset");
    ArrayNode result = tool.executeTool(args, "sess1");
    assertAll(
        () -> assertNotNull(result),
        () -> verify(generateImageTool).generateImageContent("a sunset", null, null));
  }

  @Test
  @DisplayName("web_search execute lambda delegates to webSearchTool.search")
  void webSearchExecute() throws Exception {
    when(webSearchTool.search(any())).thenReturn("search results");
    Map<ToolSpecification, dev.langchain4j.service.tool.ToolExecutor> llmTools =
        mcpTools.llmTools();
    ToolSpecification spec =
        llmTools.keySet().stream()
            .filter(t -> t.name().equals("web_search"))
            .findFirst()
            .orElseThrow();
    ToolExecutionRequest request =
        ToolExecutionRequest.builder()
            .name("web_search")
            .arguments("{\"query\":\"latest java news\"}")
            .build();
    String result = llmTools.get(spec).execute(request, "sess1");
    assertAll(
        () -> assertNotNull(result),
        () -> assertTrue(result.contains("search results")),
        () -> verify(webSearchTool).search("latest java news"));
  }

  @Test
  @DisplayName("buildPromptMessage for web_search includes the query")
  void buildPromptMessageWebSearch() {
    ObjectNode args = new ObjectMapper().createObjectNode().put("query", "spring boot 3.5");
    ToolDefinition tool =
        mcpTools.toolDefinitions().stream()
            .filter(t -> t.name().equals("web_search"))
            .findFirst()
            .orElseThrow();
    String result = mcpTools.buildPromptMessage(tool, args);
    assertTrue(result.contains("spring boot 3.5"));
  }

  @Test
  @DisplayName("buildPromptMessage for fetch_page includes the url")
  void buildPromptMessageFetchPage() {
    ObjectNode args =
        new ObjectMapper().createObjectNode().put("url", "https://example.com/article");
    ToolDefinition tool =
        ToolDefinition.of("fetch_page", "desc", List.of(), p -> false, (a, key) -> null);
    String result = mcpTools.buildPromptMessage(tool, args);
    assertTrue(result.contains("https://example.com/article"));
  }

  // ── External tool assembly ────────────────────────────────────────────────

  @Test
  @DisplayName("filterTools sets narration=true for weather, narration=false for other external")
  void externalToolsWrappedAsClusterToolDefinition() {
    ToolDefinition weather =
        ToolDefinition.of(
            "get_weather_forecast",
            "weather",
            List.of(new ToolParameter("location", "where")),
            p -> false,
            (args, key) -> null);
    ToolDefinition other =
        ToolDefinition.of("other_external", "x", List.of(), p -> false, (args, key) -> null);
    when(localConfig.allToolDefinitions()).thenReturn(List.of(weather, other));
    ClusterMcpTools tools =
        new ClusterMcpTools(
            List.of(generateImageTool, webSearchTool), emptyRegistry, localConfig, toolConfig);

    assertAll(
        () -> assertEquals(4, tools.toolDefinitions().size()),
        () ->
            assertTrue(
                tools.toolDefinitions().stream()
                    .filter(t -> t.name().equals("get_weather_forecast"))
                    .findFirst()
                    .orElseThrow()
                    .needsNarration()),
        () ->
            assertFalse(
                tools.toolDefinitions().stream()
                    .filter(t -> t.name().equals("other_external"))
                    .findFirst()
                    .orElseThrow()
                    .needsNarration()));
  }

  @Test
  @DisplayName("llmTools contains web_search (ToolMode.LLM)")
  void llmToolsContainsWebSearch() {
    Map<ToolSpecification, dev.langchain4j.service.tool.ToolExecutor> llm = mcpTools.llmTools();
    assertTrue(llm.keySet().stream().anyMatch(t -> t.name().equals("web_search")));
    assertTrue(mcpTools.toolDefinitions().stream().anyMatch(t -> t.name().equals("web_search")));
  }

  @Test
  @DisplayName("the router's own tools go where their usage says: MCP clients, the model, both")
  void routerToolsGoWhereTheirUsageSays() {
    ClusterMcpTools tools =
        new ClusterMcpTools(
            List.of(
                tool("t_mcp", ToolMode.MCP),
                tool("t_llm", ToolMode.LLM),
                tool("t_both", ToolMode.BOTH),
                tool("t_none", ToolMode.NONE)),
            emptyRegistry,
            localConfig,
            toolConfig);

    assertEquals(List.of("t_mcp", "t_both"), mcpNames(tools));
    assertEquals(List.of("t_both", "t_llm"), llmNames(tools));
  }

  @ParameterizedTest(name = "an external tool of usage {0}: for MCP clients {1}, for the model {2}")
  @CsvSource({"MCP, true, false", "LLM, false, true", "BOTH, true, true", "NONE, false, false"})
  void anExternalToolGoesWhereItsUsageSays(
      final ToolMode usage, final boolean forMcp, final boolean forTheModel) {
    when(localConfig.allToolDefinitions())
        .thenReturn(List.of(ToolDefinition.of("ext", "d", List.of(), p -> false, (a, k) -> null)));

    ClusterMcpTools tools =
        new ClusterMcpTools(List.of(), emptyRegistry, localConfig, externalToolsAre(usage));

    assertEquals(forMcp ? List.of("ext") : List.of(), mcpNames(tools));
    assertEquals(forTheModel ? List.of("ext") : List.of(), llmNames(tools));
  }

  @Test
  @DisplayName("a tool's server is internal for the router's own, else the server it came from")
  void aToolsServerIsWhereItCameFrom() {
    when(localConfig.allToolDefinitions())
        .thenReturn(
            List.of(
                ToolDefinition.of("ext", "d", List.of(), p -> false, (a, k) -> null, "remote")));

    ClusterMcpTools tools =
        new ClusterMcpTools(
            List.of(tool("mine", ToolMode.MCP)), emptyRegistry, localConfig, toolConfig);

    assertEquals("internal", tools.serverOf("mine"));
    assertEquals("remote", tools.serverOf("ext"));
    assertNull(tools.serverOf("nope"));
  }

  @Test
  @DisplayName(
      "building the tools logs how many are the router's own and how many came from outside")
  void buildingLogsTheCountsOfInternalAndExternalTools() {
    when(localConfig.allToolDefinitions())
        .thenReturn(
            List.of(
                ToolDefinition.of("ext", "d", List.of(), p -> false, (a, k) -> null, "remote")));

    try (LogCapture log = new LogCapture(ClusterMcpTools.class)) {
      new ClusterMcpTools(
          List.of(tool("both", ToolMode.BOTH)), emptyRegistry, localConfig, toolConfig);

      assertEquals(
          List.of("Tools: 2 internal tool(s), 1 external tool(s) from LocalConfig"),
          log.lines().stream().filter(l -> l.startsWith("Tools:")).toList());
    }
  }

  // ── Agent Skills: activate_skill tool ─────────────────────────────────────

  @Test
  @DisplayName("activate_skill is NOT registered when the skill registry is empty")
  void activateSkillAbsentWhenRegistryEmpty() {
    boolean present =
        mcpTools.toolDefinitions().stream().anyMatch(t -> t.name().equals("activate_skill"));
    assertFalse(present);
  }

  @Test
  @DisplayName("activate_skill IS registered, matches a 'skill' prompt, and returns the skill text")
  void activateSkillPresentWhenRegistryNonEmpty() throws Exception {
    SkillRegistry registry = new SkillRegistry("skills-fixtures");
    ClusterMcpTools tools =
        new ClusterMcpTools(
            List.of(generateImageTool, webSearchTool), registry, localConfig, toolConfig);

    ToolDefinition activate =
        tools.toolDefinitions().stream()
            .filter(t -> t.name().equals("activate_skill"))
            .findFirst()
            .orElseThrow();

    ObjectNode args = new ObjectMapper().createObjectNode().put("skill_name", "greeting");
    ArrayNode result = activate.executeTool(args, "sess_skill");

    assertAll(
        () -> assertTrue(activate.hasTool("please use the greeting skill"), "predicate matches"),
        () -> assertFalse(activate.hasTool("just chatting"), "predicate rejects unrelated prompt"),
        () -> assertTrue(activate.matcher().test("a SKILL please"), "in any case"),
        () -> assertFalse(activate.matcher().test(null), "no prompt, no match"),
        () -> assertNotNull(result),
        () -> assertTrue(result.get(0).path("text").asText().startsWith("# Skill: greeting")),
        () -> assertTrue(result.get(0).path("text").asText().contains("warm, friendly greeting")));
  }

  // ── Universal disable-by-name (tools.disabled-names[*]) ──────────────────
  // toolConfig.isDisabled(name) is checked last, across every source: internal router tools,
  // activate_skill, and external/plugin tools — regardless of usage mode.

  @Test
  @DisplayName("disabling by name removes an internal router tool from toolDefinitions")
  void disabledNameRemovesInternalTool() {
    ToolConfig cfg = new ToolConfig();
    cfg.setDisabledNames(List.of("generate_image"));
    ClusterMcpTools tools =
        new ClusterMcpTools(
            List.of(generateImageTool, webSearchTool), emptyRegistry, localConfig, cfg);

    assertFalse(tools.toolDefinitions().stream().anyMatch(t -> t.name().equals("generate_image")));
  }

  @Test
  @DisplayName("disabling by name removes the activate_skill tool even when skills are bundled")
  void disabledNameRemovesActivateSkill() throws Exception {
    ToolConfig cfg = new ToolConfig();
    cfg.setDisabledNames(List.of("activate_skill"));
    SkillRegistry registry = new SkillRegistry("skills-fixtures");
    ClusterMcpTools tools =
        new ClusterMcpTools(List.of(generateImageTool, webSearchTool), registry, localConfig, cfg);

    assertFalse(tools.toolDefinitions().stream().anyMatch(t -> t.name().equals("activate_skill")));
  }

  @Test
  @DisplayName("disabling by name removes an external LLM-mode tool from llmTools")
  void disabledNameRemovesExternalLlmTool() {
    ToolDefinition extTool =
        ToolDefinition.of("external_llm", "llm ext", List.of(), p -> false, (args, key) -> null);
    when(localConfig.allToolDefinitions()).thenReturn(List.of(extTool));
    ToolConfig cfg =
        new ToolConfig() {
          @Override
          public List<net.blantz.airouter.tools.ClusterToolDefinition> filterTools(
              List<net.blantz.airouter.tools.ClusterToolDefinition> tools) {
            return tools.stream()
                .map(t -> t.withUsage(net.blantz.airouter.utils.ToolMode.LLM))
                .collect(java.util.stream.Collectors.toList());
          }
        };
    cfg.setDisabledNames(List.of("external_llm"));
    ClusterMcpTools tools =
        new ClusterMcpTools(
            List.of(generateImageTool, webSearchTool), emptyRegistry, localConfig, cfg);

    assertFalse(tools.llmTools().keySet().stream().anyMatch(t -> t.name().equals("external_llm")));
  }

  @Test
  @DisplayName("disabling a BOTH-mode tool removes it from both toolDefinitions and llmTools")
  void disabledNameRemovesBothModeToolFromBothLists() {
    ToolDefinition extTool =
        ToolDefinition.of("ext_both", "both ext", List.of(), p -> false, (args, key) -> null);
    when(localConfig.allToolDefinitions()).thenReturn(List.of(extTool));
    ToolConfig cfg =
        new ToolConfig() {
          @Override
          public List<net.blantz.airouter.tools.ClusterToolDefinition> filterTools(
              List<net.blantz.airouter.tools.ClusterToolDefinition> tools) {
            return tools.stream()
                .map(t -> t.withUsage(net.blantz.airouter.utils.ToolMode.BOTH))
                .collect(java.util.stream.Collectors.toList());
          }
        };
    cfg.setDisabledNames(List.of("ext_both"));
    ClusterMcpTools tools =
        new ClusterMcpTools(
            List.of(generateImageTool, webSearchTool), emptyRegistry, localConfig, cfg);

    assertAll(
        () ->
            assertFalse(
                tools.toolDefinitions().stream().anyMatch(t -> t.name().equals("ext_both"))),
        () ->
            assertFalse(
                tools.llmTools().keySet().stream().anyMatch(t -> t.name().equals("ext_both"))));
  }

  @Test
  @DisplayName("an unrelated disabled name does not remove other tools")
  void disabledNameDoesNotAffectUnrelatedTools() {
    ToolConfig cfg = new ToolConfig();
    cfg.setDisabledNames(List.of("some_unrelated_tool"));
    ClusterMcpTools tools =
        new ClusterMcpTools(
            List.of(generateImageTool, webSearchTool), emptyRegistry, localConfig, cfg);

    assertTrue(tools.toolDefinitions().stream().anyMatch(t -> t.name().equals("generate_image")));
  }

  // ── dispatchToolCall / onToolCallProgress ────────────────────────────────

  @Test
  @DisplayName(
      "dispatchToolCall gives the tool a log sink for its progress while it runs, when none is"
          + " set, and counts and times the call")
  void dispatchToolCallInstallsLogSink() throws Exception {
    ProgressContext.clear();
    ArrayNode fakeContent =
        new ObjectMapper()
            .createArrayNode()
            .add(new ObjectMapper().createObjectNode().put("type", "text").put("text", "done"));
    AtomicBoolean sinkWhileRunning = new AtomicBoolean();
    when(generateImageTool.generateImageContent(any(), any(), any()))
        .thenAnswer(
            call -> {
              sinkWhileRunning.set(ProgressContext.isSet());
              return fakeContent;
            });
    ObjectNode args = new ObjectMapper().createObjectNode().put("prompt", "a sunset");
    ArrayNode result = mcpTools.dispatchToolCall("generate_image", args, "memkey");
    assertAll(
        () -> assertNotNull(result),
        () -> verify(generateImageTool).generateImageContent("a sunset", null, null),
        () -> assertTrue(sinkWhileRunning.get()),
        () -> assertFalse(ProgressContext.isSet()),
        () ->
            assertEquals(
                1,
                registry
                    .find("router.tool.calls")
                    .tags("tool", "generate_image", "server", "internal", "outcome", "ok")
                    .counter()
                    .count()),
        // the call's own time, not the time since the JVM's clock began
        () ->
            assertTrue(
                registry
                        .find("router.tool.duration")
                        .tag("tool", "generate_image")
                        .timer()
                        .totalTime(TimeUnit.SECONDS)
                    < 60));
  }

  @Test
  @DisplayName("dispatchToolCall leaves an already-set progress sink untouched")
  void dispatchToolCallKeepsExistingSink() throws Exception {
    AtomicReference<String> captured = new AtomicReference<>();
    ProgressContext.set(captured::set);
    try {
      ArrayNode fakeContent =
          new ObjectMapper()
              .createArrayNode()
              .add(new ObjectMapper().createObjectNode().put("type", "text").put("text", "done"));
      when(generateImageTool.generateImageContent(any(), any(), any())).thenReturn(fakeContent);
      ObjectNode args = new ObjectMapper().createObjectNode().put("prompt", "a sunset");
      mcpTools.dispatchToolCall("generate_image", args, "memkey");
      assertTrue(ProgressContext.isSet());
    } finally {
      ProgressContext.clear();
    }
  }

  @Test
  @DisplayName("onToolCallProgress sets the sink when non-null and clears it when null")
  void onToolCallProgressSetAndClear() {
    ProgressContext.clear();
    AtomicReference<String> captured = new AtomicReference<>();
    mcpTools.onToolCallProgress(captured::set);
    boolean setAfterInstall = ProgressContext.isSet();
    mcpTools.onToolCallProgress(null);
    boolean setAfterClear = ProgressContext.isSet();
    assertAll(() -> assertTrue(setAfterInstall), () -> assertFalse(setAfterClear));
  }

  // ── Static detection predicates ──────────────────────────────────────────

  @Nested
  @DisplayName("isImageRequest")
  class IsImageRequest {

    @Test
    void nullReturnsFalse() {
      assertFalse(GenerateImageTool.isImageRequest(null));
    }

    @Test
    void blankReturnsFalse() {
      assertFalse(GenerateImageTool.isImageRequest("   "));
    }

    @Test
    void generateImageIsTrue() {
      assertTrue(GenerateImageTool.isImageRequest("generate an image of a cat"));
    }

    @Test
    void createPictureIsTrue() {
      assertTrue(GenerateImageTool.isImageRequest("create a picture of mountains"));
    }

    @Test
    void drawArtworkIsTrue() {
      assertTrue(GenerateImageTool.isImageRequest("draw some artwork"));
    }

    @Test
    void renderPortraitIsTrue() {
      assertTrue(GenerateImageTool.isImageRequest("render a portrait"));
    }

    @Test
    void nounWithoutVerbFalse() {
      assertFalse(GenerateImageTool.isImageRequest("look at this image"));
    }

    @Test
    void verbWithoutNounFalse() {
      assertFalse(GenerateImageTool.isImageRequest("generate a poem"));
    }
  }

  @Test
  @DisplayName("an LLM call to a write tool waits in the session's pending store (Ai-router#9)")
  void llmWriteToolIsHeldInThePendingStore() throws Exception {
    final java.util.concurrent.atomic.AtomicBoolean ran =
        new java.util.concurrent.atomic.AtomicBoolean();
    final ToolDefinition write =
        ToolDefinition.of(
            "git_apply_files",
            "desc",
            List.of(new ToolParameter("files", "files")),
            p -> false,
            (args, key) -> {
              ran.set(true);
              return textContent("written");
            });
    when(localConfig.allToolDefinitions()).thenReturn(List.of(write));
    mcpTools.refresh();
    final dev.langchain4j.agent.tool.ToolExecutionRequest request =
        dev.langchain4j.agent.tool.ToolExecutionRequest.builder()
            .name("git_apply_files")
            .arguments("{\"files\":\"A.java\"}")
            .build();
    final java.util.function.Supplier<dev.langchain4j.service.tool.ToolExecutor> executor =
        () ->
            mcpTools.llmTools().entrySet().stream()
                .filter(e -> e.getKey().name().equals("git_apply_files"))
                .findFirst()
                .orElseThrow()
                .getValue();

    assertTrue(executor.get().execute(request, "s1").contains("nowhere to hold"));

    final net.blantz.airouter.memory.PendingToolCallStore store =
        new net.blantz.airouter.memory.PendingToolCallStore(10);
    mcpTools.setPendingToolCalls(store);
    assertTrue(executor.get().execute(request, "s1").contains("was not run yet"));
    final var held = store.consume("s1").orElseThrow();
    assertEquals("git_apply_files", held.toolName());
    assertEquals("A.java", held.args().path("files").asText());
    assertFalse(ran.get());
  }

  @Test
  @DisplayName("the model's fetch is checked against the session's own conversation (Ai-router#33)")
  void theModelsFetchIsCheckedAgainstTheSessionsConversation() {
    final AtomicBoolean ran = new AtomicBoolean();
    final ClusterMcpTools tools =
        new ClusterMcpTools(
            List.of(
                tool(
                    "fetch_page",
                    ToolMode.LLM,
                    (args, key) -> {
                      ran.set(true);
                      return textContent("page");
                    })),
            emptyRegistry,
            localConfig,
            toolConfig);
    final ToolExecutionRequest request =
        ToolExecutionRequest.builder()
            .name("fetch_page")
            .arguments("{\"url\":\"https://x.example/page\"}")
            .build();

    // With no session memory to read, nobody is known to have given the URL: the call is held.
    assertTrue(
        tools
            .llmTools()
            .values()
            .iterator()
            .next()
            .execute(request, "s1")
            .contains("nowhere to hold"));
    assertFalse(ran.get());

    final SessionMemoryStore memory = new SessionMemoryStore(30);
    memory.updateMessages("s1", List.of(UserMessage.from("read https://x.example/page")));
    tools.setSessionMemory(memory);
    assertTrue(tools.llmTools().values().iterator().next().execute(request, "s1").contains("page"));
    assertTrue(ran.get());
  }
}
