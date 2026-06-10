package com.lantz.airouter.utils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.tools.DeepCodeReviewTool;
import com.lantz.airouter.tools.GenerateImageTool;
import com.lantz.airouter.tools.GenerateWithPlanTool;
import com.lantz.airouter.tools.ReviewDirectoryTool;
import com.lantz.airouter.tools.ReviewFileTool;
import com.lantz.mcpserver.pojo.ToolDefinition;
import com.lantz.protocol.interfaces.LocalConfig;
import java.util.List;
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
  @Mock private LocalConfig localConfig;

  private ClusterMcpTools mcpTools;

  @BeforeEach
  void setUp() {
    when(localConfig.allToolDefinitions()).thenReturn(List.of());
    mcpTools =
        new ClusterMcpTools(
            generateImageTool,
            deepCodeReviewTool,
            reviewFileTool,
            reviewDirectoryTool,
            generateWithPlanTool,
            localConfig);
    ReflectionTestUtils.setField(mcpTools, "mcpServerName", "private-cluster");
    ReflectionTestUtils.setField(mcpTools, "mcpServerVersion", "1.0.0");
  }

  @Test
  @DisplayName("toolDefinitions returns 5 internal tools when no external tools")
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
            generateImageTool,
            deepCodeReviewTool,
            reviewFileTool,
            reviewDirectoryTool,
            generateWithPlanTool,
            localConfig);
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
            generateImageTool,
            deepCodeReviewTool,
            reviewFileTool,
            reviewDirectoryTool,
            generateWithPlanTool,
            localConfig);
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
      assertFalse(DeepCodeReviewTool.isCodeReviewRequest(null));
    }

    @Test
    void blankReturnsFalse() {
      assertFalse(DeepCodeReviewTool.isCodeReviewRequest("   "));
    }

    @Test
    void reviewWithCodeTrue() {
      assertTrue(DeepCodeReviewTool.isCodeReviewRequest("review this:\n```java\nint x=1;\n```"));
    }

    @Test
    void critiqueWithCodeTrue() {
      assertTrue(DeepCodeReviewTool.isCodeReviewRequest("critique:\n```\ncode\n```"));
    }

    @Test
    void reviewWithoutCodeFalse() {
      assertFalse(DeepCodeReviewTool.isCodeReviewRequest("review this function"));
    }

    @Test
    void codeWithoutReviewFalse() {
      assertFalse(DeepCodeReviewTool.isCodeReviewRequest("explain ```int x = 1;```"));
    }

    @Test
    void deep_code_reviewTrue() {
      assertTrue(DeepCodeReviewTool.isCodeReviewRequest("deep_code_review```java\ncode\n```"));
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
  }
}
