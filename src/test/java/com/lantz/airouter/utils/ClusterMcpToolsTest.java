package com.lantz.airouter.utils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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

  @Mock private ClusterTools clusterTools;
  @Mock private LocalConfig localConfig;
  private ClusterMcpTools mcpTools;

  @BeforeEach
  void setUp() {
    when(localConfig.allToolDefinitions()).thenReturn(List.of());
    mcpTools = new ClusterMcpTools(clusterTools, localConfig);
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
    mcpTools = new ClusterMcpTools(clusterTools, localConfig);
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
    mcpTools = new ClusterMcpTools(clusterTools, localConfig);
    ReflectionTestUtils.setField(mcpTools, "mcpServerName", "private-cluster");
    ReflectionTestUtils.setField(mcpTools, "mcpServerVersion", "1.0.0");
    when(localConfig.buildPromptMessage(any(), any())).thenReturn(null);
    // Should fall back to McpToolProvider.super.buildPromptMessage — no NPE
    assertDoesNotThrow(
        () -> mcpTools.buildPromptMessage(extTool, new ObjectMapper().createObjectNode()));
  }

  @Test
  @DisplayName("generate_image execute lambda: with image file produces base64 content")
  void generateImageExecuteWithFile() throws Exception {
    // Create the image file so the Files.exists branch is taken
    java.nio.file.Path dir = java.nio.file.Path.of("/tmp/ai-router-images");
    java.nio.file.Files.createDirectories(dir);
    java.nio.file.Path file = dir.resolve("testimg.png");
    java.nio.file.Files.write(
        file, new byte[] {(byte) 0x89, 0x50, 0x4E, 0x47}); // minimal PNG header

    String fakeUrl = "URL: http://localhost:8080/images/testimg.png";
    when(clusterTools.generateImage(any())).thenReturn(fakeUrl + "\nsome text");
    ToolDefinition tool =
        mcpTools.toolDefinitions().stream()
            .filter(t -> t.name().equals("generate_image"))
            .findFirst()
            .orElseThrow();
    ObjectNode args = new ObjectMapper().createObjectNode().put("prompt", "test image");
    ArrayNode result = tool.executeTool(args, "sess_img");
    assertAll(() -> assertNotNull(result), () -> assertTrue(result.size() >= 2));

    java.nio.file.Files.deleteIfExists(file);
  }

  // ── Execute lambdas via ToolDefinition.executeTool ───────────────────────

  @Test
  @DisplayName("deep_code_review execute lambda delegates to clusterTools.deepCodeReview")
  void deepCodeReviewExecute() throws Exception {
    when(clusterTools.deepCodeReview(any())).thenReturn("review output");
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
        () -> verify(clusterTools).deepCodeReview("int x = 1;"));
  }

  @Test
  @DisplayName("review_directory execute lambda delegates to clusterTools.reviewDirectory")
  void reviewDirectoryExecute() throws Exception {
    when(clusterTools.reviewDirectory(any())).thenReturn("directory review");
    ToolDefinition tool =
        mcpTools.toolDefinitions().stream()
            .filter(t -> t.name().equals("review_directory"))
            .findFirst()
            .orElseThrow();
    ObjectNode args = new ObjectMapper().createObjectNode().put("path", "/tmp/project");
    ArrayNode result = tool.executeTool(args, "sess1");
    assertAll(
        () -> assertNotNull(result), () -> verify(clusterTools).reviewDirectory("/tmp/project"));
  }

  @Test
  @DisplayName("generate_with_plan execute lambda delegates to clusterTools.generateWithPlan")
  void generateWithPlanExecute() throws Exception {
    when(clusterTools.generateWithPlan(any())).thenReturn("planned output");
    ToolDefinition tool =
        mcpTools.toolDefinitions().stream()
            .filter(t -> t.name().equals("generate_with_plan"))
            .findFirst()
            .orElseThrow();
    ObjectNode args = new ObjectMapper().createObjectNode().put("description", "a REST API");
    ArrayNode result = tool.executeTool(args, "sess1");
    assertAll(
        () -> assertNotNull(result), () -> verify(clusterTools).generateWithPlan("a REST API"));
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
  @DisplayName("generate_image execute lambda calls clusterTools.generateImage")
  void generateImageExecute() throws Exception {
    when(clusterTools.generateImage(any()))
        .thenReturn("URL: http://localhost:8080/images/test.png\nsome text");
    ToolDefinition tool =
        mcpTools.toolDefinitions().stream()
            .filter(t -> t.name().equals("generate_image"))
            .findFirst()
            .orElseThrow();
    ObjectNode args = new ObjectMapper().createObjectNode().put("prompt", "a sunset");
    ArrayNode result = tool.executeTool(args, "sess1");
    assertAll(() -> assertNotNull(result), () -> verify(clusterTools).generateImage("a sunset"));
  }

  // ── Static detection predicates ──────────────────────────────────────────

  @Nested
  @DisplayName("isImageRequest")
  class IsImageRequest {
    @Test
    void nullReturnsFalse() {
      assertFalse(ClusterMcpTools.isImageRequest(null));
    }

    @Test
    void blankReturnsFalse() {
      assertFalse(ClusterMcpTools.isImageRequest("   "));
    }

    @Test
    void generateImageIsTrue() {
      assertTrue(ClusterMcpTools.isImageRequest("generate an image of a cat"));
    }

    @Test
    void createPictureIsTrue() {
      assertTrue(ClusterMcpTools.isImageRequest("create a picture of mountains"));
    }

    @Test
    void drawArtworkIsTrue() {
      assertTrue(ClusterMcpTools.isImageRequest("draw some artwork"));
    }

    @Test
    void renderPortraitIsTrue() {
      assertTrue(ClusterMcpTools.isImageRequest("render a portrait"));
    }

    @Test
    void nounWithoutVerbFalse() {
      assertFalse(ClusterMcpTools.isImageRequest("look at this image"));
    }

    @Test
    void verbWithoutNounFalse() {
      assertFalse(ClusterMcpTools.isImageRequest("generate a poem"));
    }
  }

  @Nested
  @DisplayName("isCodeReviewRequest")
  class IsCodeReviewRequest {
    @Test
    void nullReturnsFalse() {
      assertFalse(ClusterMcpTools.isCodeReviewRequest(null));
    }

    @Test
    void blankReturnsFalse() {
      assertFalse(ClusterMcpTools.isCodeReviewRequest("   "));
    }

    @Test
    void reviewWithCodeTrue() {
      assertTrue(ClusterMcpTools.isCodeReviewRequest("review this:\n```java\nint x=1;\n```"));
    }

    @Test
    void critiqueWithCodeTrue() {
      assertTrue(ClusterMcpTools.isCodeReviewRequest("critique:\n```\ncode\n```"));
    }

    @Test
    void reviewWithoutCodeFalse() {
      assertFalse(ClusterMcpTools.isCodeReviewRequest("review this function"));
    }

    @Test
    void codeWithoutReviewFalse() {
      assertFalse(ClusterMcpTools.isCodeReviewRequest("explain ```int x = 1;```"));
    }

    @Test
    void deep_code_reviewTrue() {
      assertTrue(ClusterMcpTools.isCodeReviewRequest("deep_code_review```java\ncode\n```"));
    }
  }

  @Nested
  @DisplayName("isGenerateWithPlanRequest")
  class IsGenerateWithPlanRequest {
    @Test
    void nullReturnsFalse() {
      assertFalse(ClusterMcpTools.isGenerateWithPlanRequest(null));
    }

    @Test
    void blankReturnsFalse() {
      assertFalse(ClusterMcpTools.isGenerateWithPlanRequest("   "));
    }

    @Test
    void generateWithPlanTrue() {
      assertTrue(ClusterMcpTools.isGenerateWithPlanRequest("generate_with_plan a REST API"));
    }

    @Test
    void implementWithPlanTrue() {
      assertTrue(ClusterMcpTools.isGenerateWithPlanRequest("implement with a plan"));
    }

    @Test
    void buildWithPlanTrue() {
      assertTrue(ClusterMcpTools.isGenerateWithPlanRequest("build with a plan"));
    }

    @Test
    void createWithPlanTrue() {
      assertTrue(ClusterMcpTools.isGenerateWithPlanRequest("create with a plan"));
    }

    @Test
    void generateWithoutPlanFalse() {
      assertFalse(ClusterMcpTools.isGenerateWithPlanRequest("generate a service"));
    }
  }

  @Nested
  @DisplayName("isReviewDirectoryRequest")
  class IsReviewDirectoryRequest {
    @Test
    void nullReturnsFalse() {
      assertFalse(ClusterMcpTools.isReviewDirectoryRequest(null));
    }

    @Test
    void blankReturnsFalse() {
      assertFalse(ClusterMcpTools.isReviewDirectoryRequest("   "));
    }

    @Test
    void reviewDirectoryTrue() {
      assertTrue(ClusterMcpTools.isReviewDirectoryRequest("review directory /home/user/project"));
    }

    @Test
    void reviewFolderTrue() {
      assertTrue(ClusterMcpTools.isReviewDirectoryRequest("review folder ~/git/code"));
    }

    @Test
    void auditWithPathTrue() {
      assertTrue(ClusterMcpTools.isReviewDirectoryRequest("audit ~/git/myapp"));
    }

    @Test
    void analyzeWithPathTrue() {
      assertTrue(ClusterMcpTools.isReviewDirectoryRequest("analyze /usr/src/app"));
    }

    @Test
    void reviewDirectorySymbolTrue() {
      assertTrue(ClusterMcpTools.isReviewDirectoryRequest("review_directory /tmp/project"));
    }

    @Test
    void reviewWithoutPathFalse() {
      assertFalse(ClusterMcpTools.isReviewDirectoryRequest("review my code please"));
    }

    @Test
    void auditWithoutPathFalse() {
      assertFalse(ClusterMcpTools.isReviewDirectoryRequest("audit the security"));
    }
  }

  @Nested
  @DisplayName("isReviewFileRequest")
  class IsReviewFileRequest {
    @Test
    void nullReturnsFalse() {
      assertFalse(ClusterMcpTools.isReviewFileRequest(null));
    }

    @Test
    void blankReturnsFalse() {
      assertFalse(ClusterMcpTools.isReviewFileRequest("   "));
    }

    @Test
    void reviewFileTrue() {
      assertTrue(ClusterMcpTools.isReviewFileRequest("review file /home/user/Foo.java"));
    }

    @Test
    void reviewFileSymbolTrue() {
      assertTrue(ClusterMcpTools.isReviewFileRequest("review_file ~/git/Ai-router/src/Foo.java"));
    }

    @Test
    void reviewThisFileTrue() {
      assertTrue(ClusterMcpTools.isReviewFileRequest("review this file /tmp/Bar.java"));
    }

    @Test
    void analyzeFileTrue() {
      assertTrue(ClusterMcpTools.isReviewFileRequest("analyze file /src/main/Baz.java"));
    }

    @Test
    void checkFileTrue() {
      assertTrue(ClusterMcpTools.isReviewFileRequest("check file /usr/src/app/Main.java"));
    }

    @Test
    void reviewWithoutPathFalse() {
      assertFalse(ClusterMcpTools.isReviewFileRequest("review this file please"));
    }

    @Test
    void reviewDirectoryNotFile() {
      assertFalse(ClusterMcpTools.isReviewFileRequest("review directory /home/user/project"));
    }
  }
}
