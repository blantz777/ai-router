package com.lantz.airouter.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.tools.MissingToolArgumentsException;
import com.lantz.mcp.api.ToolDefinition;
import com.lantz.mcp.api.ToolParameter;
import com.lantz.mcpserver.config.McpToolProvider;
import com.lantz.protocol.backend.ChatTurn;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("ToolCallSupport")
class ToolCallSupportTest {

  @Mock private McpToolProvider mcpToolProvider;

  private ToolCallSupport toolCalls;
  private final ObjectMapper mapper = new ObjectMapper();

  @BeforeEach
  void setUp() {
    toolCalls = new ToolCallSupport();
  }

  // ── buildToolArguments ────────────────────────────────────────────────────

  @Nested
  @DisplayName("buildToolArguments")
  class BuildToolArguments {

    @Test
    @DisplayName("generate_image uses full prompt as 'prompt' arg")
    void generateImage() {
      ObjectNode args =
          toolCalls.buildToolArguments(
              mapper, mcpToolProvider, "generate_image", "a sunset over the ocean");
      assertEquals("a sunset over the ocean", args.path("prompt").asText());
    }

    @Test
    @DisplayName("generate_image: edit marker is parsed into edit_image_url + stripped prompt")
    void generateImageEditMarker() {
      ObjectNode args =
          toolCalls.buildToolArguments(
              mapper,
              mcpToolProvider,
              "generate_image",
              "[[EDIT_IMAGE_URL:http://host/images/a.png]] make the sky darker");
      assertAll(
          () -> assertEquals("http://host/images/a.png", args.path("edit_image_url").asText()),
          () -> assertEquals("make the sky darker", args.path("prompt").asText()),
          () -> assertTrue(args.path("reference_image_url").isMissingNode()));
    }

    @Test
    @DisplayName(
        "generate_image: a bare URL in the prompt becomes reference_image_url and is stripped")
    void generateImageReferenceUrl() {
      ObjectNode args =
          toolCalls.buildToolArguments(
              mapper,
              mcpToolProvider,
              "generate_image",
              "using this link http://example.com/cat.png make something similar but with a hat");
      assertAll(
          () ->
              assertEquals("http://example.com/cat.png", args.path("reference_image_url").asText()),
          () ->
              assertEquals(
                  "using this link make something similar but with a hat",
                  args.path("prompt").asText()),
          () -> assertTrue(args.path("edit_image_url").isMissingNode()));
    }

    @Test
    @DisplayName("generate_image: trailing sentence punctuation is not treated as part of the URL")
    void generateImageReferenceUrlTrimsTrailingPunctuation() {
      ObjectNode args =
          toolCalls.buildToolArguments(
              mapper,
              mcpToolProvider,
              "generate_image",
              "reference: http://example.com/cat.png. Make it bigger.");
      assertEquals("http://example.com/cat.png", args.path("reference_image_url").asText());
    }

    @Test
    @DisplayName("generate_image: only the first URL is extracted when the prompt contains several")
    void generateImageReferenceUrlOnlyFirst() {
      ObjectNode args =
          toolCalls.buildToolArguments(
              mapper,
              mcpToolProvider,
              "generate_image",
              "like http://example.com/a.png not http://example.com/b.png");
      assertEquals("http://example.com/a.png", args.path("reference_image_url").asText());
    }

    @Test
    @DisplayName(
        "generate_image: falls back to the whole prompt if stripping the URL leaves nothing")
    void generateImageReferenceUrlOnlyContent() {
      ObjectNode args =
          toolCalls.buildToolArguments(
              mapper, mcpToolProvider, "generate_image", "http://example.com/cat.png");
      assertEquals("http://example.com/cat.png", args.path("prompt").asText());
    }

    @Test
    @DisplayName("deep_code_review extracts code block from fenced markdown")
    void deepCodeReviewFenced() {
      String prompt = "Review this:\n```java\nint x = 1;\n```";
      ObjectNode args =
          toolCalls.buildToolArguments(mapper, mcpToolProvider, "deep_code_review", prompt);
      assertEquals("int x = 1;", args.path("code").asText());
    }

    @Test
    @DisplayName("deep_code_review uses full prompt when no code block present")
    void deepCodeReviewNoFence() {
      String prompt = "int x = 1;";
      ObjectNode args =
          toolCalls.buildToolArguments(mapper, mcpToolProvider, "deep_code_review", prompt);
      assertEquals("int x = 1;", args.path("code").asText());
    }

    @Test
    @DisplayName("review_directory extracts file path from prompt")
    void reviewDirectory() {
      String prompt = "review directory /home/user/projects/myapp";
      ObjectNode args =
          toolCalls.buildToolArguments(mapper, mcpToolProvider, "review_directory", prompt);
      assertEquals("/home/user/projects/myapp", args.path("path").asText());
    }

    @Test
    @DisplayName("review_file extracts file path from prompt")
    void reviewFile() {
      String prompt = "review file /home/user/projects/myapp/Foo.java";
      ObjectNode args =
          toolCalls.buildToolArguments(mapper, mcpToolProvider, "review_file", prompt);
      assertEquals("/home/user/projects/myapp/Foo.java", args.path("path").asText());
    }

    @Test
    @DisplayName("review_directory returns empty string when no path found")
    void reviewDirectoryNoPath() {
      String prompt = "review the code";
      ObjectNode args =
          toolCalls.buildToolArguments(mapper, mcpToolProvider, "review_directory", prompt);
      assertEquals("", args.path("path").asText());
    }

    @Test
    @DisplayName("review_directory strips injected XML tags before extracting path")
    void reviewDirectoryStripsInjectedTags() {
      String prompt =
          "<local-command-caveat>Caveat text here.</local-command-caveat>\n\n"
              + "Please review directory: /Users/brian/git/Ai-router/src";
      ObjectNode args =
          toolCalls.buildToolArguments(mapper, mcpToolProvider, "review_directory", prompt);
      assertEquals("/Users/brian/git/Ai-router/src", args.path("path").asText());
    }

    @Test
    @DisplayName("generate_with_plan uses full prompt as 'description' arg")
    void generateWithPlan() {
      String prompt = "build me a REST API";
      ObjectNode args =
          toolCalls.buildToolArguments(mapper, mcpToolProvider, "generate_with_plan", prompt);
      assertEquals("build me a REST API", args.path("description").asText());
    }

    @Test
    @DisplayName("unknown tool with known parameter uses first param name")
    void unknownToolWithParam() {
      ToolDefinition td =
          ToolDefinition.of(
              "custom_tool",
              "desc",
              List.of(new ToolParameter("query", "The query")),
              p -> false,
              (args, key) -> mapper.createArrayNode());
      when(mcpToolProvider.toolDefinitions()).thenReturn(List.of(td));

      ObjectNode args =
          toolCalls.buildToolArguments(mapper, mcpToolProvider, "custom_tool", "my query text");
      assertEquals("my query text", args.path("query").asText());
    }

    @Test
    @DisplayName("unknown tool with location parameter extracts location from prompt")
    void unknownToolWithLocationParam() {
      ToolDefinition td =
          ToolDefinition.of(
              "get_weather",
              "desc",
              List.of(new ToolParameter("location", "City name")),
              p -> false,
              (args, key) -> mapper.createArrayNode());
      when(mcpToolProvider.toolDefinitions()).thenReturn(List.of(td));

      ObjectNode args =
          toolCalls.buildToolArguments(
              mapper, mcpToolProvider, "get_weather", "what is the weather in Tampa");
      // Should extract location from prompt
      assertNotNull(args.path("location").asText());
    }

    @Test
    @DisplayName("unknown tool not in registry falls back to 'input' param name")
    void unknownToolNotInRegistry() {
      when(mcpToolProvider.toolDefinitions()).thenReturn(List.of());

      ObjectNode args =
          toolCalls.buildToolArguments(mapper, mcpToolProvider, "mystery_tool", "some text");
      assertEquals("some text", args.path("input").asText());
    }

    @Test
    @DisplayName("unknown tool with extra required params throws MissingToolArgumentsException")
    void unknownToolWithExtraRequiredParamsThrows() {
      ToolDefinition td =
          ToolDefinition.of(
              "add_comment_to_pending_review",
              "desc",
              List.of(
                  new ToolParameter("body", "Comment body"),
                  new ToolParameter("owner", "Repo owner"),
                  new ToolParameter("repo", "Repo name")),
              p -> false,
              (args, key) -> mapper.createArrayNode());
      when(mcpToolProvider.toolDefinitions()).thenReturn(List.of(td));

      MissingToolArgumentsException ex =
          assertThrows(
              MissingToolArgumentsException.class,
              () ->
                  toolCalls.buildToolArguments(
                      mapper, mcpToolProvider, "add_comment_to_pending_review", "some body text"));
      assertEquals("add_comment_to_pending_review", ex.toolName());
      assertEquals(List.of("owner", "repo"), ex.missingParameters());
    }

    @Test
    @DisplayName("unknown tool with extra optional params does not throw")
    void unknownToolWithExtraOptionalParamsDoesNotThrow() {
      ToolDefinition td =
          ToolDefinition.of(
              "search_things",
              "desc",
              List.of(
                  new ToolParameter("query", "Search text"),
                  new ToolParameter("limit", "Max results", true)),
              p -> false,
              (args, key) -> mapper.createArrayNode());
      when(mcpToolProvider.toolDefinitions()).thenReturn(List.of(td));

      ObjectNode args =
          toolCalls.buildToolArguments(mapper, mcpToolProvider, "search_things", "widgets");
      assertEquals("widgets", args.path("query").asText());
    }
  }

  // ── extractTextFromToolResult ─────────────────────────────────────────────

  @Nested
  @DisplayName("extractTextFromToolResult")
  class ExtractTextFromToolResult {

    @Test
    @DisplayName("extracts text from single text item")
    void singleTextItem() {
      ArrayNode result = mapper.createArrayNode();
      result.addObject().put("type", "text").put("text", "hello world");
      assertEquals("hello world", toolCalls.extractTextFromToolResult(result));
    }

    @Test
    @DisplayName("concatenates multiple text items")
    void multipleTextItems() {
      ArrayNode result = mapper.createArrayNode();
      result.addObject().put("type", "text").put("text", "part1 ");
      result.addObject().put("type", "text").put("text", "part2");
      assertEquals("part1 part2", toolCalls.extractTextFromToolResult(result));
    }

    @Test
    @DisplayName("skips non-text items")
    void skipsNonTextItems() {
      ArrayNode result = mapper.createArrayNode();
      result.addObject().put("type", "image").put("data", "base64...");
      result.addObject().put("type", "text").put("text", "only this");
      assertEquals("only this", toolCalls.extractTextFromToolResult(result));
    }

    @Test
    @DisplayName("returns empty string for empty array")
    void emptyArray() {
      ArrayNode result = mapper.createArrayNode();
      assertEquals("", toolCalls.extractTextFromToolResult(result));
    }
  }

  // ── extractLocation (via buildToolArguments for unknown location tool) ─────

  @Nested
  @DisplayName("extractLocation via buildToolArguments")
  class ExtractLocation {

    private ToolDefinition weatherTool() {
      return ToolDefinition.of(
          "get_weather_forecast",
          "Get weather",
          List.of(new ToolParameter("location", "City name")),
          p -> false,
          (args, key) -> mapper.createArrayNode());
    }

    @Test
    @DisplayName("extracts location via 'in <place>' pattern")
    void inPattern() {
      when(mcpToolProvider.toolDefinitions()).thenReturn(List.of(weatherTool()));
      ObjectNode args =
          toolCalls.buildToolArguments(
              mapper,
              mcpToolProvider,
              "get_weather_forecast",
              "What is the weather in New York today?");
      assertEquals("New York", args.get("location").asText());
    }

    @Test
    @DisplayName("extracts location via 'for <place>' pattern")
    void forPattern() {
      when(mcpToolProvider.toolDefinitions()).thenReturn(List.of(weatherTool()));
      ObjectNode args =
          toolCalls.buildToolArguments(
              mapper, mcpToolProvider, "get_weather_forecast", "forecast for Boston tomorrow");
      assertEquals("Boston", args.get("location").asText());
    }

    @Test
    @DisplayName("strips leading weather word when no in/for pattern")
    void stripsWeatherWord() {
      when(mcpToolProvider.toolDefinitions()).thenReturn(List.of(weatherTool()));
      ObjectNode args =
          toolCalls.buildToolArguments(
              mapper, mcpToolProvider, "get_weather_forecast", "weather London");
      assertEquals("London", args.get("location").asText());
    }

    @Test
    @DisplayName("uses last line when prompt is multiline (prior context prepended)")
    void multilineUsesLastLine() {
      when(mcpToolProvider.toolDefinitions()).thenReturn(List.of(weatherTool()));
      ObjectNode args =
          toolCalls.buildToolArguments(
              mapper,
              mcpToolProvider,
              "get_weather_forecast",
              "what is the weather in Miami?\nwhat about in Seattle?");
      assertEquals("Seattle", args.get("location").asText());
    }
  }

  // ── extractPath relative path branch ──────────────────────────────────────

  @Nested
  @DisplayName("extractPath relative paths via buildToolArguments")
  class ExtractPathRelative {

    @Test
    @DisplayName("extracts a ./ relative path before the absolute pattern")
    void relativePath() {
      // "./src/main" matches the relative-path regex (rel.find() true branch) and must be
      // returned as-is rather than being consumed by the absolute-path branch.
      ObjectNode args =
          toolCalls.buildToolArguments(
              mapper, mcpToolProvider, "review_directory", "please review ./src/main/java");
      assertEquals("./src/main/java", args.path("path").asText());
    }

    @Test
    @DisplayName("extracts a ../ parent-relative path")
    void parentRelativePath() {
      ObjectNode args =
          toolCalls.buildToolArguments(
              mapper, mcpToolProvider, "review_file", "look at ../sibling/Foo.java");
      assertEquals("../sibling/Foo.java", args.path("path").asText());
    }
  }

  @Nested
  @DisplayName("buildToolArguments — empty parameters branch")
  class BuildToolArgumentsEmptyParams {

    @Test
    @DisplayName("tool found in registry with empty params: falls back to 'input' key")
    void toolWithEmptyParamsList() {
      // A tool that exists in registry but has NO parameters → flatMap returns empty →
      // orElse("input")
      ToolDefinition td =
          ToolDefinition.of(
              "no_param_tool",
              "desc",
              List.of(), // no parameters
              p -> false,
              (args, key) -> mapper.createArrayNode());
      when(mcpToolProvider.toolDefinitions()).thenReturn(List.of(td));

      ObjectNode args =
          toolCalls.buildToolArguments(mapper, mcpToolProvider, "no_param_tool", "some input");
      assertEquals("some input", args.path("input").asText());
    }
  }

  // ── narrationPrompt ───────────────────────────────────────────────────────

  @Nested
  @DisplayName("narrationPrompt")
  class NarrationPrompt {

    @Test
    @DisplayName("carries the question and forbids a \"Based on…\" opener")
    void withQuestion() {
      String prompt = ToolCallSupport.narrationPrompt("Who stars in VisionQuest?", "Paul Bettany");
      assertAll(
          () -> assertTrue(prompt.startsWith("Question: Who stars in VisionQuest?")),
          () -> assertTrue(prompt.contains("Paul Bettany")),
          () -> assertTrue(prompt.contains("Answer the question")),
          () -> assertTrue(prompt.contains("Do not open with a phrase like")),
          () -> assertTrue(prompt.contains("say so explicitly rather than guessing")),
          () -> assertFalse(prompt.contains("based on this data")));
    }

    @Test
    @DisplayName("null question → plain presentation prompt")
    void nullQuestion() {
      String prompt = ToolCallSupport.narrationPrompt(null, "Comment posted.");
      assertAll(
          () -> assertTrue(prompt.startsWith("Information:")),
          () -> assertFalse(prompt.contains("Question:")),
          () -> assertTrue(prompt.contains("Present this information")),
          () -> assertTrue(prompt.contains("Do not open with a phrase like")));
    }

    @Test
    @DisplayName("blank question → plain presentation prompt")
    void blankQuestion() {
      String prompt = ToolCallSupport.narrationPrompt("   ", "Comment posted.");
      assertTrue(prompt.startsWith("Information:"));
    }
  }

  // ── withImageEdit ─────────────────────────────────────────────────────────

  @Nested
  @DisplayName("withImageEdit")
  class WithImageEdit {

    private final List<ChatTurn> history =
        List.of(
            new ChatTurn("user", "draw a cat"),
            new ChatTurn("assistant", "![Generated image](http://h/old.png)\n\nDownload: x"),
            new ChatTurn("user", "thanks"),
            new ChatTurn("assistant", "![Generated image](http://h/new.png)"));

    @Test
    @DisplayName("a reference to the previous image marks the newest generated image's URL")
    void marksTheNewestImage() {
      assertEquals(
          "[[EDIT_IMAGE_URL:http://h/new.png]] make that image darker",
          toolCalls.withImageEdit("make that image darker", history));
    }

    @Test
    @DisplayName("no image reference leaves the prompt alone")
    void noReference() {
      assertEquals("draw a dog", toolCalls.withImageEdit("draw a dog", history));
    }

    @Test
    @DisplayName("a reference without any generated image leaves the prompt alone")
    void noImageInHistory() {
      assertEquals(
          "make that image darker",
          toolCalls.withImageEdit(
              "make that image darker",
              List.of(new ChatTurn("user", "hi"), new ChatTurn("assistant", "Hello!"))));
    }
  }

  // ── toolResultNarrationPrompt ─────────────────────────────────────────────

  @Nested
  @DisplayName("toolResultNarrationPrompt")
  class ToolResultNarrationPrompt {

    @Test
    @DisplayName("the question is passed through for a weather question")
    void weatherQuestion() {
      String prompt =
          ToolCallSupport.toolResultNarrationPrompt(
              "what's the weather in Boston?", "# Weather for Boston\nSunny");
      assertTrue(prompt.startsWith("Question: what's the weather in Boston?"));
    }

    @Test
    @DisplayName("a bare place name asked of the weather tool becomes a weather question")
    void barePlace() {
      String prompt =
          ToolCallSupport.toolResultNarrationPrompt("Tampa, FL", "# Weather for Tampa\nRain");
      assertTrue(prompt.startsWith("Question: What is the weather in Tampa, FL?"));
    }

    @Test
    @DisplayName("Use-tool prefix and mcp slash name are removed")
    void prefixesRemoved() {
      assertAll(
          () ->
              assertTrue(
                  ToolCallSupport.toolResultNarrationPrompt(
                          "Use get_weather_forecast: forecast for Miami", "# Weather for Miami")
                      .startsWith("Question: forecast for Miami")),
          () ->
              assertTrue(
                  ToolCallSupport.toolResultNarrationPrompt(
                          "/mcp__private-cluster__web_search who is Kirk", "Kirk is a captain")
                      .startsWith("Question: who is Kirk")),
          () ->
              assertTrue(
                  ToolCallSupport.toolResultNarrationPrompt("Use web_search:", "result")
                      .startsWith("Question: Use web_search:")));
    }

    @Test
    @DisplayName("no question, or a non-weather result, is not rewritten")
    void noRewrite() {
      assertAll(
          () ->
              assertTrue(
                  ToolCallSupport.toolResultNarrationPrompt(null, "# Weather for X")
                      .startsWith("Information:")),
          () ->
              assertTrue(
                  ToolCallSupport.toolResultNarrationPrompt("   ", "# Weather for X")
                      .startsWith("Information:")),
          () ->
              assertTrue(
                  ToolCallSupport.toolResultNarrationPrompt("Tampa", null)
                      .startsWith("Question: Tampa")),
          () ->
              assertTrue(
                  ToolCallSupport.toolResultNarrationPrompt("Tampa", "Some page")
                      .startsWith("Question: Tampa")));
    }
  }
}
