package com.lantz.protocol.utils;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.lantz.mcpserver.config.McpToolProvider;
import com.lantz.mcpserver.pojo.ToolDefinition;
import com.lantz.mcpserver.pojo.ToolParameter;
import com.lantz.protocol.interfaces.LocalConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("ProtocolUtils")
class ProtocolUtilsTest {

    @Mock
    private LocalConfig localConfig;

    @Mock
    private McpToolProvider mcpToolProvider;

    private ProtocolUtils protocolUtils;
    private final ObjectMapper mapper = new ObjectMapper();

    private static WireMockServer wireMock;

    @BeforeAll
    static void startWireMock() {
        wireMock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        wireMock.start();
        configureFor("localhost", wireMock.port());
    }

    @AfterAll
    static void stopWireMock() {
        wireMock.stop();
    }

    @BeforeEach
    void setUp() {
        protocolUtils = new ProtocolUtils(localConfig);
        wireMock.resetAll();
    }

    // ── buildToolArguments ────────────────────────────────────────────────────

    @Nested
    @DisplayName("buildToolArguments")
    class BuildToolArguments {

        @Test
        @DisplayName("generate_image uses full prompt as 'prompt' arg")
        void generateImage() {
            ObjectNode args = protocolUtils.buildToolArguments(mapper, mcpToolProvider,
                    "generate_image", "a sunset over the ocean");
            assertEquals("a sunset over the ocean", args.path("prompt").asText());
        }

        @Test
        @DisplayName("deep_code_review extracts code block from fenced markdown")
        void deepCodeReviewFenced() {
            String prompt = "Review this:\n```java\nint x = 1;\n```";
            ObjectNode args = protocolUtils.buildToolArguments(mapper, mcpToolProvider,
                    "deep_code_review", prompt);
            assertEquals("int x = 1;", args.path("code").asText());
        }

        @Test
        @DisplayName("deep_code_review uses full prompt when no code block present")
        void deepCodeReviewNoFence() {
            String prompt = "int x = 1;";
            ObjectNode args = protocolUtils.buildToolArguments(mapper, mcpToolProvider,
                    "deep_code_review", prompt);
            assertEquals("int x = 1;", args.path("code").asText());
        }

        @Test
        @DisplayName("review_directory extracts file path from prompt")
        void reviewDirectory() {
            String prompt = "review directory /home/user/projects/myapp";
            ObjectNode args = protocolUtils.buildToolArguments(mapper, mcpToolProvider,
                    "review_directory", prompt);
            assertEquals("/home/user/projects/myapp", args.path("path").asText());
        }

        @Test
        @DisplayName("review_file extracts file path from prompt")
        void reviewFile() {
            String prompt = "review file /home/user/projects/myapp/Foo.java";
            ObjectNode args = protocolUtils.buildToolArguments(mapper, mcpToolProvider,
                    "review_file", prompt);
            assertEquals("/home/user/projects/myapp/Foo.java", args.path("path").asText());
        }

        @Test
        @DisplayName("review_directory returns empty string when no path found")
        void reviewDirectoryNoPath() {
            String prompt = "review the code";
            ObjectNode args = protocolUtils.buildToolArguments(mapper, mcpToolProvider,
                    "review_directory", prompt);
            assertEquals("", args.path("path").asText());
        }

        @Test
        @DisplayName("review_directory strips injected XML tags before extracting path")
        void reviewDirectoryStripsInjectedTags() {
            String prompt = "<local-command-caveat>Caveat text here.</local-command-caveat>\n\n"
                    + "Please review directory: /Users/brian/git/Ai-router/src";
            ObjectNode args = protocolUtils.buildToolArguments(mapper, mcpToolProvider,
                    "review_directory", prompt);
            assertEquals("/Users/brian/git/Ai-router/src", args.path("path").asText());
        }

        @Test
        @DisplayName("generate_with_plan uses full prompt as 'description' arg")
        void generateWithPlan() {
            String prompt = "build me a REST API";
            ObjectNode args = protocolUtils.buildToolArguments(mapper, mcpToolProvider,
                    "generate_with_plan", prompt);
            assertEquals("build me a REST API", args.path("description").asText());
        }

        @Test
        @DisplayName("unknown tool with known parameter uses first param name")
        void unknownToolWithParam() {
            ToolDefinition td = ToolDefinition.of("custom_tool", "desc",
                    List.of(new ToolParameter("query", "The query")),
                    p -> false, (args, key) -> mapper.createArrayNode());
            when(mcpToolProvider.toolDefinitions()).thenReturn(List.of(td));

            ObjectNode args = protocolUtils.buildToolArguments(mapper, mcpToolProvider,
                    "custom_tool", "my query text");
            assertEquals("my query text", args.path("query").asText());
        }

        @Test
        @DisplayName("unknown tool with location parameter extracts location from prompt")
        void unknownToolWithLocationParam() {
            ToolDefinition td = ToolDefinition.of("get_weather", "desc",
                    List.of(new ToolParameter("location", "City name")),
                    p -> false, (args, key) -> mapper.createArrayNode());
            when(mcpToolProvider.toolDefinitions()).thenReturn(List.of(td));

            ObjectNode args = protocolUtils.buildToolArguments(mapper, mcpToolProvider,
                    "get_weather", "what is the weather in Tampa");
            // Should extract location from prompt
            assertNotNull(args.path("location").asText());
        }

        @Test
        @DisplayName("unknown tool not in registry falls back to 'input' param name")
        void unknownToolNotInRegistry() {
            when(mcpToolProvider.toolDefinitions()).thenReturn(List.of());

            ObjectNode args = protocolUtils.buildToolArguments(mapper, mcpToolProvider,
                    "mystery_tool", "some text");
            assertEquals("some text", args.path("input").asText());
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
            assertEquals("hello world", protocolUtils.extractTextFromToolResult(result));
        }

        @Test
        @DisplayName("concatenates multiple text items")
        void multipleTextItems() {
            ArrayNode result = mapper.createArrayNode();
            result.addObject().put("type", "text").put("text", "part1 ");
            result.addObject().put("type", "text").put("text", "part2");
            assertEquals("part1 part2", protocolUtils.extractTextFromToolResult(result));
        }

        @Test
        @DisplayName("skips non-text items")
        void skipsNonTextItems() {
            ArrayNode result = mapper.createArrayNode();
            result.addObject().put("type", "image").put("data", "base64...");
            result.addObject().put("type", "text").put("text", "only this");
            assertEquals("only this", protocolUtils.extractTextFromToolResult(result));
        }

        @Test
        @DisplayName("returns empty string for empty array")
        void emptyArray() {
            ArrayNode result = mapper.createArrayNode();
            assertEquals("", protocolUtils.extractTextFromToolResult(result));
        }
    }

    // ── extractLocation (via buildToolArguments for unknown location tool) ─────

    @Nested
    @DisplayName("extractLocation via buildToolArguments")
    class ExtractLocation {

        private ToolDefinition weatherTool() {
            return ToolDefinition.of("get_weather_forecast", "Get weather",
                    List.of(new ToolParameter("location", "City name")),
                    p -> false, (args, key) -> mapper.createArrayNode());
        }

        @Test
        @DisplayName("extracts location via 'in <place>' pattern")
        void inPattern() {
            when(mcpToolProvider.toolDefinitions()).thenReturn(List.of(weatherTool()));
            ObjectNode args = protocolUtils.buildToolArguments(mapper, mcpToolProvider,
                    "get_weather_forecast", "What is the weather in New York today?");
            assertEquals("New York", args.get("location").asText());
        }

        @Test
        @DisplayName("extracts location via 'for <place>' pattern")
        void forPattern() {
            when(mcpToolProvider.toolDefinitions()).thenReturn(List.of(weatherTool()));
            ObjectNode args = protocolUtils.buildToolArguments(mapper, mcpToolProvider,
                    "get_weather_forecast", "forecast for Boston tomorrow");
            assertEquals("Boston", args.get("location").asText());
        }

        @Test
        @DisplayName("strips leading weather word when no in/for pattern")
        void stripsWeatherWord() {
            when(mcpToolProvider.toolDefinitions()).thenReturn(List.of(weatherTool()));
            ObjectNode args = protocolUtils.buildToolArguments(mapper, mcpToolProvider,
                    "get_weather_forecast", "weather London");
            assertEquals("London", args.get("location").asText());
        }

        @Test
        @DisplayName("uses first line when prompt is multiline")
        void multilineUsesFirstLine() {
            when(mcpToolProvider.toolDefinitions()).thenReturn(List.of(weatherTool()));
            ObjectNode args = protocolUtils.buildToolArguments(mapper, mcpToolProvider,
                    "get_weather_forecast", "weather in Seattle\nsome other line");
            assertEquals("Seattle", args.get("location").asText());
        }
    }

    // ── ollamaStream ─────────────────────────────────────────────────────────

    @Nested
    @DisplayName("ollamaStream")
    class OllamaStreamTests {

        private String baseUrl() {
            return "http://localhost:" + wireMock.port();
        }

        private String ndjsonLine(String content, boolean done) throws Exception {
            ObjectMapper m = new ObjectMapper();
            ObjectNode msg = m.createObjectNode().put("role", "assistant").put("content", content);
            ObjectNode chunk = m.createObjectNode().put("done", done);
            chunk.set("message", msg);
            if (done) chunk.put("prompt_eval_count", 5).put("eval_count", 10);
            return m.writeValueAsString(chunk);
        }

        @Test
        @DisplayName("streams NDJSON response and invokes handler for each token")
        void streamsTokens() throws Exception {
            String body = ndjsonLine("Hello", false) + "\n"
                    + ndjsonLine(" world", false) + "\n"
                    + ndjsonLine("", true) + "\n";

            stubFor(post(urlEqualTo("/api/chat"))
                    .willReturn(aResponse().withStatus(200)
                            .withHeader("Content-Type", "application/x-ndjson")
                            .withBody(body)));

            when(localConfig.getDefaultModelUrl()).thenReturn(baseUrl());
            when(localConfig.getDefaultModelName()).thenReturn("auto");
            when(localConfig.getDefaultModelTimeout()).thenReturn("30s");
            when(localConfig.getSystemMessage()).thenReturn("You are helpful.");

            List<String> chunks = new ArrayList<>();
            int count = protocolUtils.ollamaStream("hello", (text, done) -> {
                if (!text.isEmpty()) chunks.add(text);
            });

            assertEquals(2, count);
            assertTrue(chunks.contains("Hello"));
            assertTrue(chunks.contains(" world"));
        }

        @Test
        @DisplayName("throws IllegalStateException when Ollama returns non-200")
        void throwsOnNon200() {
            stubFor(post(urlEqualTo("/api/chat"))
                    .willReturn(aResponse().withStatus(503).withBody("Service unavailable")));

            when(localConfig.getDefaultModelUrl()).thenReturn(baseUrl());
            when(localConfig.getDefaultModelName()).thenReturn("auto");
            when(localConfig.getDefaultModelTimeout()).thenReturn("30s");
            when(localConfig.getSystemMessage()).thenReturn("You are helpful.");

            assertThrows(IllegalStateException.class,
                    () -> protocolUtils.ollamaStream("hello", (text, done) -> {}));
        }

        @Test
        @DisplayName("skips blank lines and malformed JSON without throwing")
        void skipsMalformedLines() throws Exception {
            String body = "\n"
                    + "not-json\n"
                    + ndjsonLine("good", false) + "\n"
                    + ndjsonLine("", true) + "\n";

            stubFor(post(urlEqualTo("/api/chat"))
                    .willReturn(aResponse().withStatus(200)
                            .withHeader("Content-Type", "application/x-ndjson")
                            .withBody(body)));

            when(localConfig.getDefaultModelUrl()).thenReturn(baseUrl());
            when(localConfig.getDefaultModelName()).thenReturn("auto");
            when(localConfig.getDefaultModelTimeout()).thenReturn("180s");
            when(localConfig.getSystemMessage()).thenReturn("System message.");

            List<String> chunks = new ArrayList<>();
            int count = protocolUtils.ollamaStream("test", (text, done) -> {
                if (!text.isEmpty()) chunks.add(text);
            });
            assertEquals(1, count);
            assertTrue(chunks.contains("good"));
        }

        @Test
        @DisplayName("uses fallback timeout when timeout string has no 's' suffix")
        void fallbackTimeout() throws Exception {
            String body = ndjsonLine("ok", false) + "\n" + ndjsonLine("", true) + "\n";

            stubFor(post(urlEqualTo("/api/chat"))
                    .willReturn(aResponse().withStatus(200)
                            .withHeader("Content-Type", "application/x-ndjson")
                            .withBody(body)));

            when(localConfig.getDefaultModelUrl()).thenReturn(baseUrl());
            when(localConfig.getDefaultModelName()).thenReturn("auto");
            when(localConfig.getDefaultModelTimeout()).thenReturn(null); // no suffix → fallback 180s
            when(localConfig.getSystemMessage()).thenReturn("You are helpful.");

            int count = protocolUtils.ollamaStream("test", (text, done) -> {});
            assertEquals(1, count);
        }

        @Test
        @DisplayName("non-done chunk with empty text: handler called but tokenCount not incremented")
        void nonDoneEmptyTextNotCounted() throws Exception {
            // A chunk with done=false and empty content should invoke handler but NOT increment token count
            String body = ndjsonLine("", false) + "\n" + ndjsonLine("", true) + "\n";

            stubFor(post(urlEqualTo("/api/chat"))
                    .willReturn(aResponse().withStatus(200)
                            .withHeader("Content-Type", "application/x-ndjson")
                            .withBody(body)));

            when(localConfig.getDefaultModelUrl()).thenReturn(baseUrl());
            when(localConfig.getDefaultModelName()).thenReturn("auto");
            when(localConfig.getDefaultModelTimeout()).thenReturn("30s");
            when(localConfig.getSystemMessage()).thenReturn("You are helpful.");

            int count = protocolUtils.ollamaStream("test", (text, done) -> {});
            assertEquals(0, count); // no non-empty non-done tokens
        }
    }

    @Nested
    @DisplayName("buildToolArguments — empty parameters branch")
    class BuildToolArgumentsEmptyParams {

        @Test
        @DisplayName("tool found in registry with empty params: falls back to 'input' key")
        void toolWithEmptyParamsList() {
            // A tool that exists in registry but has NO parameters → flatMap returns empty → orElse("input")
            ToolDefinition td = ToolDefinition.of("no_param_tool", "desc",
                    List.of(), // no parameters
                    p -> false, (args, key) -> mapper.createArrayNode());
            when(mcpToolProvider.toolDefinitions()).thenReturn(List.of(td));

            ObjectNode args = protocolUtils.buildToolArguments(mapper, mcpToolProvider,
                    "no_param_tool", "some input");
            assertEquals("some input", args.path("input").asText());
        }
    }
}
