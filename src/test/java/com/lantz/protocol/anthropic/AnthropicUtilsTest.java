package com.lantz.protocol.anthropic;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("AnthropicUtils")
class AnthropicUtilsTest {

    private AnthropicUtils utils;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        utils = new AnthropicUtils();
    }

    // ── stripSystemReminders ──────────────────────────────────────────────────

    @Nested
    @DisplayName("stripSystemReminders")
    class StripSystemReminders {

        @Test
        @DisplayName("returns empty string for null input")
        void nullInput() {
            assertEquals("", utils.stripSystemReminders(null));
        }

        @Test
        @DisplayName("returns empty string for blank input")
        void blankInput() {
            assertEquals("", utils.stripSystemReminders("   "));
        }

        @Test
        @DisplayName("strips system-reminder tags and their content")
        void stripsSystemReminder() {
            String input = "Hello <system-reminder>some reminder text</system-reminder> world";
            assertEquals("Hello world", utils.stripSystemReminders(input));
        }

        @Test
        @DisplayName("strips command-name tags")
        void stripsCommandName() {
            String input = "<command-name>mcp__cluster__generate_image</command-name>user text";
            assertEquals("user text", utils.stripSystemReminders(input));
        }

        @Test
        @DisplayName("strips command-message tags")
        void stripsCommandMessage() {
            String input = "<command-message>some description</command-message>user text";
            assertEquals("user text", utils.stripSystemReminders(input));
        }

        @Test
        @DisplayName("strips local-command-stdout tags")
        void stripsLocalCommandStdout() {
            String input = "text <local-command-stdout>output</local-command-stdout> more";
            assertEquals("text more", utils.stripSystemReminders(input));
        }

        @Test
        @DisplayName("strips local-command-stderr tags")
        void stripsLocalCommandStderr() {
            String input = "text <local-command-stderr>error</local-command-stderr> more";
            assertEquals("text more", utils.stripSystemReminders(input));
        }

        @Test
        @DisplayName("keeps command-args content but removes tags")
        void keepsCommandArgsContent() {
            String input = "<command-args>the actual user argument</command-args>";
            assertEquals("the actual user argument", utils.stripSystemReminders(input));
        }

        @Test
        @DisplayName("keeps session content but removes tags")
        void keepsSessionContent() {
            String input = "<session>real content here</session>";
            assertEquals("real content here", utils.stripSystemReminders(input));
        }

        @Test
        @DisplayName("handles multiline system-reminder blocks")
        void multilineSystemReminder() {
            String input = "pre\n<system-reminder>\nline1\nline2\n</system-reminder>\npost";
            String result = utils.stripSystemReminders(input);
            assertTrue(result.contains("pre"));
            assertTrue(result.contains("post"));
            assertFalse(result.contains("line1"));
            assertFalse(result.contains("line2"));
        }

        @Test
        @DisplayName("collapses multiple spaces after stripping")
        void collapsesSpaces() {
            String input = "a  b   c";
            assertEquals("a b c", utils.stripSystemReminders(input));
        }

        @Test
        @DisplayName("plain text with no tags is returned as-is (trimmed)")
        void plainText() {
            assertEquals("hello world", utils.stripSystemReminders("  hello world  "));
        }
    }

    // ── extractToolResultText ─────────────────────────────────────────────────

    @Nested
    @DisplayName("extractToolResultText")
    class ExtractToolResultText {

        @Test
        @DisplayName("returns null for body with no messages")
        void noMessages() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            assertNull(utils.extractToolResultText(body));
        }

        @Test
        @DisplayName("returns null for empty messages array")
        void emptyMessages() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            body.putArray("messages");
            assertNull(utils.extractToolResultText(body));
        }

        @Test
        @DisplayName("returns null when last message is not user role")
        void lastMessageNotUser() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            ArrayNode messages = body.putArray("messages");
            ObjectNode msg = messages.addObject();
            msg.put("role", "assistant");
            msg.putArray("content");
            assertNull(utils.extractToolResultText(body));
        }

        @Test
        @DisplayName("returns null when content is not an array")
        void contentNotArray() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            ArrayNode messages = body.putArray("messages");
            ObjectNode msg = messages.addObject();
            msg.put("role", "user");
            msg.put("content", "plain text");
            assertNull(utils.extractToolResultText(body));
        }

        @Test
        @DisplayName("returns null when content array has no tool_result block")
        void noToolResultBlock() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            ArrayNode messages = body.putArray("messages");
            ObjectNode msg = messages.addObject();
            msg.put("role", "user");
            ArrayNode content = msg.putArray("content");
            content.addObject().put("type", "text").put("text", "hello");
            assertNull(utils.extractToolResultText(body));
        }

        @Test
        @DisplayName("extracts text when tool_result content is a plain string")
        void toolResultTextString() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            ArrayNode messages = body.putArray("messages");
            ObjectNode msg = messages.addObject();
            msg.put("role", "user");
            ArrayNode content = msg.putArray("content");
            ObjectNode block = content.addObject();
            block.put("type", "tool_result");
            block.put("content", "the result text");
            assertEquals("the result text", utils.extractToolResultText(body));
        }

        @Test
        @DisplayName("extracts text when tool_result content is a text-type array")
        void toolResultTextArray() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            ArrayNode messages = body.putArray("messages");
            ObjectNode msg = messages.addObject();
            msg.put("role", "user");
            ArrayNode content = msg.putArray("content");
            ObjectNode block = content.addObject();
            block.put("type", "tool_result");
            ArrayNode innerContent = block.putArray("content");
            innerContent.addObject().put("type", "text").put("text", "part1 ");
            innerContent.addObject().put("type", "text").put("text", "part2");
            assertEquals("part1 part2", utils.extractToolResultText(body));
        }

        @Test
        @DisplayName("skips non-text items in tool_result content array")
        void skipsNonTextItems() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            ArrayNode messages = body.putArray("messages");
            ObjectNode msg = messages.addObject();
            msg.put("role", "user");
            ArrayNode content = msg.putArray("content");
            ObjectNode block = content.addObject();
            block.put("type", "tool_result");
            ArrayNode innerContent = block.putArray("content");
            innerContent.addObject().put("type", "image").put("source", "data");
            innerContent.addObject().put("type", "text").put("text", "actual text");
            assertEquals("actual text", utils.extractToolResultText(body));
        }
    }

    // ── extractSlashCommandTool ───────────────────────────────────────────────

    @Nested
    @DisplayName("extractSlashCommandTool")
    class ExtractSlashCommandTool {

        @Test
        @DisplayName("returns null for null input")
        void nullInput() {
            assertNull(utils.extractSlashCommandTool(null));
        }

        @Test
        @DisplayName("returns null for blank input")
        void blankInput() {
            assertNull(utils.extractSlashCommandTool("   "));
        }

        @Test
        @DisplayName("extracts tool name from command-name tag")
        void fromCommandNameTag() {
            String raw = "<command-name>mcp__private-cluster__generate_image</command-name>";
            assertEquals("generate_image", utils.extractSlashCommandTool(raw));
        }

        @Test
        @DisplayName("extracts tool name from command-message tag")
        void fromCommandMessageTag() {
            String raw = "<command-message>mcp__private-cluster__deep_code_review</command-message>";
            assertEquals("deep_code_review", utils.extractSlashCommandTool(raw));
        }

        @Test
        @DisplayName("extracts tool name from command-name tag with leading slash")
        void withLeadingSlash() {
            String raw = "<command-name>/mcp__private-cluster__generate_with_plan</command-name>";
            assertEquals("generate_with_plan", utils.extractSlashCommandTool(raw));
        }

        @Test
        @DisplayName("extracts tool name from local-command-stdout Unknown command pattern")
        void fromUnknownCommandStdout() {
            String raw = "<local-command-stdout>Unknown command: mcp__private-cluster__review_directory</local-command-stdout>";
            assertEquals("review_directory", utils.extractSlashCommandTool(raw));
        }

        @Test
        @DisplayName("returns null for plain text with no MCP tags")
        void noMcpTags() {
            assertNull(utils.extractSlashCommandTool("just a plain message"));
        }
    }

    // ── extractSlashCommandArgs ───────────────────────────────────────────────

    @Nested
    @DisplayName("extractSlashCommandArgs")
    class ExtractSlashCommandArgs {

        @Test
        @DisplayName("returns null for null input")
        void nullInput() {
            assertNull(utils.extractSlashCommandArgs(null));
        }

        @Test
        @DisplayName("returns null for blank input")
        void blankInput() {
            assertNull(utils.extractSlashCommandArgs("   "));
        }

        @Test
        @DisplayName("extracts content from command-args tag")
        void extractsContent() {
            String raw = "<command-args>my image prompt here</command-args>";
            assertEquals("my image prompt here", utils.extractSlashCommandArgs(raw));
        }

        @Test
        @DisplayName("returns null when command-args tag is absent")
        void noTag() {
            assertNull(utils.extractSlashCommandArgs("plain text no tag"));
        }

        @Test
        @DisplayName("returns null when command-args content is blank")
        void blankContent() {
            assertNull(utils.extractSlashCommandArgs("<command-args>   </command-args>"));
        }
    }

    // ── extractInlineSlashCommandArgs ─────────────────────────────────────────

    @Nested
    @DisplayName("extractInlineSlashCommandArgs")
    class ExtractInlineSlashCommandArgs {

        @Test
        @DisplayName("returns null for null input")
        void nullInput() {
            assertNull(utils.extractInlineSlashCommandArgs(null));
        }

        @Test
        @DisplayName("returns null for blank input")
        void blankInput() {
            assertNull(utils.extractInlineSlashCommandArgs("   "));
        }

        @Test
        @DisplayName("extracts inline args from slash-command line")
        void extractsArgs() {
            String raw = "/mcp__private-cluster__generate_image a sunset over the ocean";
            assertEquals("a sunset over the ocean", utils.extractInlineSlashCommandArgs(raw));
        }

        @Test
        @DisplayName("works without leading slash")
        void withoutSlash() {
            String raw = "mcp__private-cluster__generate_image a sunset";
            assertEquals("a sunset", utils.extractInlineSlashCommandArgs(raw));
        }

        @Test
        @DisplayName("returns null when no slash-command line present")
        void noSlashCommand() {
            assertNull(utils.extractInlineSlashCommandArgs("plain text message"));
        }

        @Test
        @DisplayName("returns null when slash-command line has no args")
        void noArgs() {
            assertNull(utils.extractInlineSlashCommandArgs("/mcp__private-cluster__generate_image"));
        }
    }
}
