package com.lantz.airouter.utils;

import static com.lantz.airouter.utils.ClusterMcpTools.arg;
import static com.lantz.airouter.utils.ClusterMcpTools.textContent;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.config.ExternalMcpConfig;
import com.lantz.airouter.skills.SkillRegistry;
import com.lantz.airouter.tools.DeepCodeReviewTool;
import com.lantz.airouter.tools.GenerateImageTool;
import com.lantz.airouter.tools.GenerateWithPlanTool;
import com.lantz.airouter.tools.ReviewDirectoryTool;
import com.lantz.airouter.tools.ReviewFileTool;
import com.lantz.airouter.tools.RouterTool;
import com.lantz.airouter.tools.WebSearchTool;
import com.lantz.mcpserver.ToolExecutor;
import com.lantz.mcpserver.pojo.ToolDefinition;
import com.lantz.mcpserver.pojo.ToolParameter;
import com.lantz.protocol.interfaces.LocalConfig;
import com.lantz.protocol.interfaces.ProgressContext;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
@DisplayName("ClusterMcpTools")
class ClusterMcpToolsTest {

  @Mock private GenerateImageTool generateImageTool;
  @Mock private DeepCodeReviewTool deepCodeReviewTool;
  @Mock private ReviewFileTool reviewFileTool;
  @Mock private ReviewDirectoryTool reviewDirectoryTool;
  @Mock private GenerateWithPlanTool generateWithPlanTool;
  @Mock private WebSearchTool webSearchTool;
  @Mock private LocalConfig localConfig;

  // Used for direct predicate-method tests (isCodeReviewRequest is an instance method).
  private static final DeepCodeReviewTool CODE_REVIEW_CHECKER = new DeepCodeReviewTool(null);

  // "skills" base contains only README.md (no SKILL.md) → loads to an EMPTY registry, so the
  // activate_skill tool is NOT registered in the default fixture.
  private final SkillRegistry emptyRegistry = new SkillRegistry("skills");
  private final ExternalMcpConfig externalMcpConfig = new ExternalMcpConfig();

  private ClusterMcpTools mcpTools;

  @BeforeEach
  void setUp() {
    when(localConfig.allToolDefinitions()).thenReturn(List.of());

    stubRouterTool(
        generateImageTool,
        "generate_image",
        List.of(new ToolParameter("prompt", "image prompt")),
        GenerateImageTool::isImageRequest,
        (args, key) -> generateImageTool.generateImageContent(arg(args, "prompt")));

    stubRouterTool(
        deepCodeReviewTool,
        "deep_code_review",
        List.of(new ToolParameter("code", "source code")),
        p -> false,
        (args, key) -> textContent(deepCodeReviewTool.deepCodeReview(arg(args, "code"))));

    stubRouterTool(
        reviewFileTool,
        "review_file",
        List.of(new ToolParameter("path", "file path")),
        ReviewFileTool::isReviewFileRequest,
        (args, key) -> textContent(reviewFileTool.reviewFile(arg(args, "path"))));

    stubRouterTool(
        reviewDirectoryTool,
        "review_directory",
        List.of(new ToolParameter("path", "directory path")),
        ReviewDirectoryTool::isReviewDirectoryRequest,
        (args, key) -> textContent(reviewDirectoryTool.reviewDirectory(arg(args, "path"))));

    stubRouterTool(
        generateWithPlanTool,
        "generate_with_plan",
        List.of(new ToolParameter("description", "feature description")),
        GenerateWithPlanTool::isGenerateWithPlanRequest,
        (args, key) ->
            textContent(generateWithPlanTool.generateWithPlan(arg(args, "description"))));

    stubRouterTool(
        webSearchTool,
        "web_search",
        List.of(new ToolParameter("query", "search query")),
        WebSearchTool::isWebSearchRequest,
        (args, key) -> textContent(webSearchTool.search(arg(args, "query"))));

    mcpTools =
        new ClusterMcpTools(
            List.of(
                generateImageTool,
                deepCodeReviewTool,
                reviewFileTool,
                reviewDirectoryTool,
                generateWithPlanTool,
                webSearchTool),
            emptyRegistry,
            localConfig,
            externalMcpConfig);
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
    // Default interface methods are not called automatically on Mockito mocks; invoke each default
    // explicitly so that toClusterToolDefinition() builds a real ClusterToolDefinition instance.
    doCallRealMethod().when(mock).toClusterToolDefinition();
    doCallRealMethod().when(mock).needsNarration();
    doCallRealMethod().when(mock).usage();
    doCallRealMethod().when(mock).source();
  }

  @Test
  @DisplayName(
      "toolDefinitions returns 5 internal tools when no external tools (web_search is LLM-only)")
  void toolDefinitions() {
    List<ToolDefinition> tools = mcpTools.toolDefinitions();
    assertEquals(5, tools.size());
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
            List.of(
                generateImageTool,
                deepCodeReviewTool,
                reviewFileTool,
                reviewDirectoryTool,
                generateWithPlanTool,
                webSearchTool),
            emptyRegistry,
            localConfig,
            externalMcpConfig);
    ReflectionTestUtils.setField(mcpTools, "mcpServerName", "private-cluster");
    ReflectionTestUtils.setField(mcpTools, "mcpServerVersion", "1.0.0");
    when(localConfig.buildPromptMessage(any(), any())).thenReturn("external prompt");
    String result = mcpTools.buildPromptMessage(extTool, null);
    assertEquals("external prompt", result);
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
  @DisplayName("buildPromptMessage for deep_code_review wraps code in block")
  void buildPromptMessageCodeReview() {
    ObjectNode args = new ObjectMapper().createObjectNode().put("code", "int x = 1;");
    ToolDefinition tool =
        mcpTools.toolDefinitions().stream()
            .filter(t -> t.name().equals("deep_code_review"))
            .findFirst()
            .orElseThrow();
    String result = mcpTools.buildPromptMessage(tool, args);
    assertAll(
        () -> assertTrue(result.contains("int x = 1;")), () -> assertTrue(result.contains("```")));
  }

  @Test
  @DisplayName("buildPromptMessage for generate_with_plan includes description")
  void buildPromptMessageGenerateWithPlan() {
    ObjectNode args = new ObjectMapper().createObjectNode().put("description", "a REST API");
    ToolDefinition tool =
        mcpTools.toolDefinitions().stream()
            .filter(t -> t.name().equals("generate_with_plan"))
            .findFirst()
            .orElseThrow();
    String result = mcpTools.buildPromptMessage(tool, args);
    assertTrue(result.contains("a REST API"));
  }

  @Test
  @DisplayName("buildPromptMessage for review_directory includes path")
  void buildPromptMessageReviewDirectory() {
    ObjectNode args = new ObjectMapper().createObjectNode().put("path", "/tmp/project");
    ToolDefinition tool =
        mcpTools.toolDefinitions().stream()
            .filter(t -> t.name().equals("review_directory"))
            .findFirst()
            .orElseThrow();
    String result = mcpTools.buildPromptMessage(tool, args);
    assertTrue(result.contains("/tmp/project"));
  }

  @Test
  @DisplayName("buildPromptMessage for review_file includes path")
  void buildPromptMessageReviewFile() {
    ObjectNode args = new ObjectMapper().createObjectNode().put("path", "/tmp/Foo.java");
    ToolDefinition tool =
        mcpTools.toolDefinitions().stream()
            .filter(t -> t.name().equals("review_file"))
            .findFirst()
            .orElseThrow();
    String result = mcpTools.buildPromptMessage(tool, args);
    assertTrue(result.contains("/tmp/Foo.java"));
  }

  @Test
  @DisplayName("buildPromptMessage external tool falls back to super when localConfig returns null")
  void buildPromptMessageExternalFallback() {
    ToolDefinition extTool =
        ToolDefinition.of("unknown_tool", "desc", List.of(), p -> false, (args, key) -> null);
    when(localConfig.allToolDefinitions()).thenReturn(List.of(extTool));
    mcpTools =
        new ClusterMcpTools(
            List.of(
                generateImageTool,
                deepCodeReviewTool,
                reviewFileTool,
                reviewDirectoryTool,
                generateWithPlanTool,
                webSearchTool),
            emptyRegistry,
            localConfig,
            externalMcpConfig);
    ReflectionTestUtils.setField(mcpTools, "mcpServerName", "private-cluster");
    ReflectionTestUtils.setField(mcpTools, "mcpServerVersion", "1.0.0");
    when(localConfig.buildPromptMessage(any(), any())).thenReturn(null);
    assertDoesNotThrow(
        () -> mcpTools.buildPromptMessage(extTool, new ObjectMapper().createObjectNode()));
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
    when(generateImageTool.generateImageContent(any())).thenReturn(fakeContent);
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
        () -> verify(generateImageTool).generateImageContent("test image"));
  }

  @Test
  @DisplayName("deep_code_review execute lambda delegates to deepCodeReviewTool.deepCodeReview")
  void deepCodeReviewExecute() throws Exception {
    when(deepCodeReviewTool.deepCodeReview(any())).thenReturn("review output");
    ToolDefinition tool =
        mcpTools.toolDefinitions().stream()
            .filter(t -> t.name().equals("deep_code_review"))
            .findFirst()
            .orElseThrow();
    ObjectNode args = new ObjectMapper().createObjectNode().put("code", "int x = 1;");
    ArrayNode result = tool.executeTool(args, "sess1");
    assertAll(
        () -> assertNotNull(result),
        () -> assertTrue(result.get(0).path("text").asText().contains("review output")),
        () -> verify(deepCodeReviewTool).deepCodeReview("int x = 1;"));
  }

  @Test
  @DisplayName("review_directory execute lambda delegates to reviewDirectoryTool.reviewDirectory")
  void reviewDirectoryExecute() throws Exception {
    when(reviewDirectoryTool.reviewDirectory(any())).thenReturn("directory review");
    ToolDefinition tool =
        mcpTools.toolDefinitions().stream()
            .filter(t -> t.name().equals("review_directory"))
            .findFirst()
            .orElseThrow();
    ObjectNode args = new ObjectMapper().createObjectNode().put("path", "/tmp/project");
    ArrayNode result = tool.executeTool(args, "sess1");
    assertAll(
        () -> assertNotNull(result),
        () -> verify(reviewDirectoryTool).reviewDirectory("/tmp/project"));
  }

  @Test
  @DisplayName(
      "generate_with_plan execute lambda delegates to generateWithPlanTool.generateWithPlan")
  void generateWithPlanExecute() throws Exception {
    when(generateWithPlanTool.generateWithPlan(any())).thenReturn("planned output");
    ToolDefinition tool =
        mcpTools.toolDefinitions().stream()
            .filter(t -> t.name().equals("generate_with_plan"))
            .findFirst()
            .orElseThrow();
    ObjectNode args = new ObjectMapper().createObjectNode().put("description", "a REST API");
    ArrayNode result = tool.executeTool(args, "sess1");
    assertAll(
        () -> assertNotNull(result),
        () -> verify(generateWithPlanTool).generateWithPlan("a REST API"));
  }

  @Test
  @DisplayName("arg throws when required argument is missing")
  void argMissingThrows() {
    ToolDefinition tool =
        mcpTools.toolDefinitions().stream()
            .filter(t -> t.name().equals("deep_code_review"))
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
    when(generateImageTool.generateImageContent(any())).thenReturn(fakeContent);
    ToolDefinition tool =
        mcpTools.toolDefinitions().stream()
            .filter(t -> t.name().equals("generate_image"))
            .findFirst()
            .orElseThrow();
    ObjectNode args = new ObjectMapper().createObjectNode().put("prompt", "a sunset");
    ArrayNode result = tool.executeTool(args, "sess1");
    assertAll(
        () -> assertNotNull(result),
        () -> verify(generateImageTool).generateImageContent("a sunset"));
  }

  @Test
  @DisplayName("review_file execute lambda delegates to reviewFileTool.reviewFile")
  void reviewFileExecute() throws Exception {
    when(reviewFileTool.reviewFile(any())).thenReturn("file review");
    ToolDefinition tool =
        mcpTools.toolDefinitions().stream()
            .filter(t -> t.name().equals("review_file"))
            .findFirst()
            .orElseThrow();
    ObjectNode args = new ObjectMapper().createObjectNode().put("path", "/tmp/Foo.java");
    ArrayNode result = tool.executeTool(args, "sess1");
    assertAll(
        () -> assertNotNull(result),
        () -> assertTrue(result.get(0).path("text").asText().contains("file review")),
        () -> verify(reviewFileTool).reviewFile("/tmp/Foo.java"));
  }

  @Test
  @DisplayName("web_search execute lambda delegates to webSearchTool.search")
  void webSearchExecute() throws Exception {
    when(webSearchTool.search(any())).thenReturn("search results");
    // web_search is ToolMode.LLM so it lives in llmTools(), not toolDefinitions()
    ToolDefinition tool =
        mcpTools.llmTools().stream()
            .filter(t -> t.name().equals("web_search"))
            .findFirst()
            .orElseThrow();
    ObjectNode args = new ObjectMapper().createObjectNode().put("query", "latest java news");
    ArrayNode result = tool.executeTool(args, "sess1");
    assertAll(
        () -> assertNotNull(result),
        () -> assertTrue(result.get(0).path("text").asText().contains("search results")),
        () -> verify(webSearchTool).search("latest java news"));
  }

  @Test
  @DisplayName("buildPromptMessage for web_search includes the query")
  void buildPromptMessageWebSearch() {
    ObjectNode args = new ObjectMapper().createObjectNode().put("query", "spring boot 3.5");
    // web_search is ToolMode.LLM so it lives in llmTools(), not toolDefinitions()
    ToolDefinition tool =
        mcpTools.llmTools().stream()
            .filter(t -> t.name().equals("web_search"))
            .findFirst()
            .orElseThrow();
    String result = mcpTools.buildPromptMessage(tool, args);
    assertTrue(result.contains("spring boot 3.5"));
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
            List.of(
                generateImageTool,
                deepCodeReviewTool,
                reviewFileTool,
                reviewDirectoryTool,
                generateWithPlanTool,
                webSearchTool),
            emptyRegistry,
            localConfig,
            externalMcpConfig);

    assertAll(
        () -> assertEquals(7, tools.toolDefinitions().size()),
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
    List<com.lantz.airouter.tools.ClusterToolDefinition> llm = mcpTools.llmTools();
    assertTrue(llm.stream().anyMatch(t -> t.name().equals("web_search")));
    assertFalse(mcpTools.toolDefinitions().stream().anyMatch(t -> t.name().equals("web_search")));
  }

  @Test
  @DisplayName("external tool with ToolMode.LLM appears in llmTools, not in toolDefinitions")
  void externalLlmToolAppearsInLlmTools() {
    ToolDefinition extTool =
        ToolDefinition.of("external_llm", "llm ext", List.of(), p -> false, (args, key) -> null);
    when(localConfig.allToolDefinitions()).thenReturn(List.of(extTool));
    ExternalMcpConfig llmConfig =
        new ExternalMcpConfig() {
          @Override
          public List<com.lantz.airouter.tools.ClusterToolDefinition> filterTools(
              List<com.lantz.airouter.tools.ClusterToolDefinition> tools) {
            return tools.stream()
                .map(t -> t.withUsage(com.lantz.airouter.utils.ToolMode.LLM))
                .collect(java.util.stream.Collectors.toList());
          }
        };
    ClusterMcpTools tools =
        new ClusterMcpTools(
            List.of(
                generateImageTool,
                deepCodeReviewTool,
                reviewFileTool,
                reviewDirectoryTool,
                generateWithPlanTool,
                webSearchTool),
            emptyRegistry,
            localConfig,
            llmConfig);
    assertAll(
        () -> assertTrue(tools.llmTools().stream().anyMatch(t -> t.name().equals("external_llm"))),
        () ->
            assertFalse(
                tools.toolDefinitions().stream().anyMatch(t -> t.name().equals("external_llm"))));
  }

  // ── Agent Skills: activate_skill tool ─────────────────────────────────────

  @Test
  @DisplayName("activate_skill is NOT registered when the skill registry is empty")
  void activateSkillAbsentWhenRegistryEmpty() {
    // setUp() wires emptyRegistry ("skills" base → no SKILL.md → empty).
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
            List.of(
                generateImageTool,
                deepCodeReviewTool,
                reviewFileTool,
                reviewDirectoryTool,
                generateWithPlanTool,
                webSearchTool),
            registry,
            localConfig,
            externalMcpConfig);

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
        () -> assertNotNull(result),
        () -> assertTrue(result.get(0).path("text").asText().startsWith("# Skill: greeting")),
        () -> assertTrue(result.get(0).path("text").asText().contains("warm, friendly greeting")));
  }

  // ── dispatchToolCall / onToolCallProgress ────────────────────────────────

  @Test
  @DisplayName("dispatchToolCall installs a log sink when no progress context is set")
  void dispatchToolCallInstallsLogSink() throws Exception {
    ProgressContext.clear();
    when(deepCodeReviewTool.deepCodeReview(any())).thenReturn("reviewed");
    ObjectNode args = new ObjectMapper().createObjectNode().put("code", "int x = 1;");
    ArrayNode result = mcpTools.dispatchToolCall("deep_code_review", args, "memkey");
    assertAll(
        () -> assertNotNull(result),
        () -> verify(deepCodeReviewTool).deepCodeReview("int x = 1;"),
        // log sink was installed for the call and cleared afterwards
        () -> assertFalse(ProgressContext.isSet()));
  }

  @Test
  @DisplayName("dispatchToolCall leaves an already-set progress sink untouched")
  void dispatchToolCallKeepsExistingSink() throws Exception {
    AtomicReference<String> captured = new AtomicReference<>();
    ProgressContext.set(captured::set);
    try {
      when(deepCodeReviewTool.deepCodeReview(any())).thenReturn("reviewed");
      ObjectNode args = new ObjectMapper().createObjectNode().put("code", "int y = 2;");
      mcpTools.dispatchToolCall("deep_code_review", args, "memkey");
      // The pre-existing sink must survive the call (installedLogSink branch == false).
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

  @Nested
  @DisplayName("isCodeReviewRequest")
  class IsCodeReviewRequest {

    @Test
    void nullReturnsFalse() {
      assertFalse(CODE_REVIEW_CHECKER.isCodeReviewRequest(null));
    }

    @Test
    void blankReturnsFalse() {
      assertFalse(CODE_REVIEW_CHECKER.isCodeReviewRequest("   "));
    }

    @Test
    void reviewWithCodeTrue() {
      assertTrue(CODE_REVIEW_CHECKER.isCodeReviewRequest("review this:\n```java\nint x=1;\n```"));
    }

    @Test
    void critiqueWithCodeTrue() {
      assertTrue(CODE_REVIEW_CHECKER.isCodeReviewRequest("critique:\n```\ncode\n```"));
    }

    @Test
    void reviewWithoutCodeFalse() {
      assertFalse(CODE_REVIEW_CHECKER.isCodeReviewRequest("review this function"));
    }

    @Test
    void codeWithoutReviewFalse() {
      assertFalse(CODE_REVIEW_CHECKER.isCodeReviewRequest("explain ```int x = 1;```"));
    }

    @Test
    void deep_code_reviewTrue() {
      assertTrue(CODE_REVIEW_CHECKER.isCodeReviewRequest("deep_code_review```java\ncode\n```"));
    }
  }

  @Nested
  @DisplayName("isGenerateWithPlanRequest")
  class IsGenerateWithPlanRequest {

    @Test
    void nullReturnsFalse() {
      assertFalse(GenerateWithPlanTool.isGenerateWithPlanRequest(null));
    }

    @Test
    void blankReturnsFalse() {
      assertFalse(GenerateWithPlanTool.isGenerateWithPlanRequest("   "));
    }

    @Test
    void generateWithPlanTrue() {
      assertTrue(GenerateWithPlanTool.isGenerateWithPlanRequest("generate_with_plan a REST API"));
    }

    @Test
    void implementWithPlanTrue() {
      assertTrue(GenerateWithPlanTool.isGenerateWithPlanRequest("implement with a plan"));
    }

    @Test
    void buildWithPlanTrue() {
      assertTrue(GenerateWithPlanTool.isGenerateWithPlanRequest("build with a plan"));
    }

    @Test
    void createWithPlanTrue() {
      assertTrue(GenerateWithPlanTool.isGenerateWithPlanRequest("create with a plan"));
    }

    @Test
    void generateWithoutPlanFalse() {
      assertFalse(GenerateWithPlanTool.isGenerateWithPlanRequest("generate a service"));
    }
  }

  @Nested
  @DisplayName("isReviewDirectoryRequest")
  class IsReviewDirectoryRequest {

    @Test
    void nullReturnsFalse() {
      assertFalse(ReviewDirectoryTool.isReviewDirectoryRequest(null));
    }

    @Test
    void blankReturnsFalse() {
      assertFalse(ReviewDirectoryTool.isReviewDirectoryRequest("   "));
    }

    @Test
    void reviewDirectoryTrue() {
      assertTrue(
          ReviewDirectoryTool.isReviewDirectoryRequest("review directory /home/user/project"));
    }

    @Test
    void reviewFolderTrue() {
      assertTrue(ReviewDirectoryTool.isReviewDirectoryRequest("review folder ~/git/code"));
    }

    @Test
    void auditWithPathTrue() {
      assertTrue(ReviewDirectoryTool.isReviewDirectoryRequest("audit ~/git/myapp"));
    }

    @Test
    void analyzeWithPathTrue() {
      assertTrue(ReviewDirectoryTool.isReviewDirectoryRequest("analyze /usr/src/app"));
    }

    @Test
    void reviewDirectorySymbolTrue() {
      assertTrue(ReviewDirectoryTool.isReviewDirectoryRequest("review_directory /tmp/project"));
    }

    @Test
    void reviewWithoutPathFalse() {
      assertFalse(ReviewDirectoryTool.isReviewDirectoryRequest("review my code please"));
    }

    @Test
    void auditWithoutPathFalse() {
      assertFalse(ReviewDirectoryTool.isReviewDirectoryRequest("audit the security"));
    }

    @Test
    @DisplayName("'review the directory' is the deciding verb (distinct from 'review directory')")
    void reviewTheDirectoryTrue() {
      // Contains "review the directory" but NOT the substring "review directory" — forces the
      // dedicated OR-operand to be the deciding true branch.
      assertTrue(ReviewDirectoryTool.isReviewDirectoryRequest("review the directory ~/proj"));
    }

    @Test
    @DisplayName("'review the project' is the deciding verb")
    void reviewTheProjectTrue() {
      assertTrue(ReviewDirectoryTool.isReviewDirectoryRequest("review the project /home/me/app"));
    }

    @Test
    @DisplayName("British 'analyse' is the deciding verb")
    void analyseBritishTrue() {
      assertTrue(ReviewDirectoryTool.isReviewDirectoryRequest("analyse /usr/src/app"));
    }

    @Test
    @DisplayName("bare '.' current-directory token satisfies the second hasPath alternative")
    void bareDotPathTrue() {
      // No slash-based path, so the first path regex fails; the trailing " ." matches the
      // (\\s|:)\\.(\\s|$) alternative — exercising the second hasPath OR-branch.
      assertTrue(ReviewDirectoryTool.isReviewDirectoryRequest("audit ."));
    }
  }

  @Nested
  @DisplayName("isReviewFileRequest")
  class IsReviewFileRequest {

    @Test
    void nullReturnsFalse() {
      assertFalse(ReviewFileTool.isReviewFileRequest(null));
    }

    @Test
    void blankReturnsFalse() {
      assertFalse(ReviewFileTool.isReviewFileRequest("   "));
    }

    @Test
    void reviewFileTrue() {
      assertTrue(ReviewFileTool.isReviewFileRequest("review file /home/user/Foo.java"));
    }

    @Test
    void reviewFileSymbolTrue() {
      assertTrue(ReviewFileTool.isReviewFileRequest("review_file ~/git/Ai-router/src/Foo.java"));
    }

    @Test
    void reviewThisFileTrue() {
      assertTrue(ReviewFileTool.isReviewFileRequest("review this file /tmp/Bar.java"));
    }

    @Test
    void analyzeFileTrue() {
      assertTrue(ReviewFileTool.isReviewFileRequest("analyze file /src/main/Baz.java"));
    }

    @Test
    void checkFileTrue() {
      assertTrue(ReviewFileTool.isReviewFileRequest("check file /usr/src/app/Main.java"));
    }

    @Test
    void reviewWithoutPathFalse() {
      assertFalse(ReviewFileTool.isReviewFileRequest("review this file please"));
    }

    @Test
    void reviewDirectoryNotFile() {
      assertFalse(ReviewFileTool.isReviewFileRequest("review directory /home/user/project"));
    }

    @Test
    @DisplayName("British 'analyse file' is the deciding verb")
    void analyseFileBritishTrue() {
      // Covers the "analyse file" OR-operand specifically (distinct from "analyze file").
      assertTrue(ReviewFileTool.isReviewFileRequest("analyse file /src/main/Baz.java"));
    }
  }
}
