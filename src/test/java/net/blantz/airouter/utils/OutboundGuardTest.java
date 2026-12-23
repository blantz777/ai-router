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
package net.blantz.airouter.utils;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import java.util.List;
import org.junit.jupiter.api.Test;

class OutboundGuardTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  private static ObjectNode args(final String key, final String value) {
    return JSON.createObjectNode().put(key, value);
  }

  private static ToolExecutionResultMessage result(final String text) {
    return ToolExecutionResultMessage.from(
        ToolExecutionRequest.builder().id("1").name("web_search").arguments("{}").build(), text);
  }

  @Test
  void aFetchRunsOnlyForAUrlTheConversationGave() {
    final List<ChatMessage> conversation =
        List.of(
            SystemMessage.from("see https://system.example/rules"),
            UserMessage.from("Read https://Docs.Example.com/guide/ and tell me."),
            AiMessage.from("I'll fetch https://model.example/made-up"),
            result("1. JDK 28\nhttp://openjdk.org/projects/jdk/28/#features\n"),
            UserMessage.from(
                TextContent.from("Documents: see (https://wiki.example/Borg)."),
                ImageContent.from("https://img.example/a.png")));
    // Given by the user, in another case and with a trailing slash; from a search result, with a
    // fragment and http; from a retrieved document, in parentheses.
    assertThat(
            OutboundGuard.check(
                "fetch_page", args("url", "https://docs.example.com/guide"), conversation))
        .isNull();
    assertThat(
            OutboundGuard.check(
                "fetch_page", args("url", "https://openjdk.org/projects/jdk/28/"), conversation))
        .isNull();
    assertThat(
            OutboundGuard.check(
                "fetch_page", args("url", "https://wiki.example/Borg"), conversation))
        .isNull();
    // The model's own text, the system message, an image, a query added to a given URL: held.
    assertThat(
            OutboundGuard.check(
                "fetch_page", args("url", "https://model.example/made-up"), conversation))
        .contains("isn't one you or a tool result gave");
    assertThat(
            OutboundGuard.check(
                "fetch_page", args("url", "https://system.example/rules"), conversation))
        .isNotNull();
    assertThat(
            OutboundGuard.check(
                "fetch_page", args("url", "https://img.example/a.png"), conversation))
        .isNotNull();
    assertThat(
            OutboundGuard.check(
                "fetch_page",
                args("url", "https://wiki.example/Borg?q=my+secret+plans"),
                conversation))
        .isNotNull();
    assertThat(OutboundGuard.check("fetch_page", JSON.createObjectNode(), conversation))
        .isNotNull();
    assertThat(
            OutboundGuard.check("fetch_page", args("url", "https://docs.example.com/guide"), null))
        .isNotNull();
  }

  @Test
  void aSearchIsHeldForAnUnknownUrlAKeyOrALongQuery() {
    final List<ChatMessage> conversation = List.of(UserMessage.from("compare https://a.example/x"));
    assertThat(
            OutboundGuard.check("web_search", args("query", "jdk 28 release date"), conversation))
        .isNull();
    assertThat(
            OutboundGuard.check(
                "web_search", args("query", "reviews of https://a.example/x"), conversation))
        .isNull();
    // A version string, a long word with no digit or a long number with no letter is fine.
    assertThat(
            OutboundGuard.check(
                "web_search",
                args("query", "antidisestablishmentarianism_and_more_words"),
                conversation))
        .isNull();
    assertThat(
            OutboundGuard.check(
                "web_search", args("query", "123456789012345678901234567890"), conversation))
        .isNull();
    assertThat(
            OutboundGuard.check(
                "web_search", args("query", "see https://evil.example/c"), conversation))
        .contains("URL you didn't give");
    assertThat(
            OutboundGuard.check(
                "web_search",
                args("query", "sk-ant-api03-AbCdEf1234567890GhIjKl what is this"),
                conversation))
        .contains("key or token");
    assertThat(OutboundGuard.check("web_search", args("query", "x".repeat(301)), conversation))
        .contains("301 characters");
    assertThat(OutboundGuard.check("web_search", args("query", "x".repeat(300)), conversation))
        .isNull();
  }

  @Test
  void aWeatherPlaceIsHeldOnlyWhenLong() {
    assertThat(
            OutboundGuard.check("get_weather_forecast", args("location", "Boston, MA"), List.of()))
        .isNull();
    assertThat(
            OutboundGuard.check(
                "get_weather_forecast", args("location", "y".repeat(100)), List.of()))
        .isNull();
    assertThat(
            OutboundGuard.check(
                "get_weather_forecast", args("location", "y".repeat(101)), List.of()))
        .contains("101 characters");
  }

  @Test
  void otherToolsAreNotChecked() {
    assertThat(
            OutboundGuard.check(
                "git_cat_file", args("ref", "https://evil.example/" + "z".repeat(400)), List.of()))
        .isNull();
  }

  @Test
  void urlsAreComparedNormalised() {
    assertThat(OutboundGuard.normal("HTTP://Example.COM/a/b/?x=1#top)."))
        .isEqualTo("https://example.com/a/b?x=1");
    assertThat(OutboundGuard.normal("not a url")).isEqualTo("not a url");
    assertThat(OutboundGuard.normal("https://exa mple.com/")).isEqualTo("https://exa mple.com/");
    assertThat(OutboundGuard.normal("mailto:x@example.com")).isEqualTo("mailto:x@example.com");
    assertThat(OutboundGuard.normal("https://example.com")).isEqualTo("https://example.com");
    // Punctuation a sentence put after the URL isn't part of it.
    assertThat(OutboundGuard.normal("https://a.example/x).")).isEqualTo("https://a.example/x");
    assertThat(OutboundGuard.normal("https://a.example/x.")).isEqualTo("https://a.example/x");
    assertThat(OutboundGuard.normal(".)")).isEmpty();
    // A fragment goes, from text that isn't a URL too.
    assertThat(OutboundGuard.normal("#top")).isEmpty();
    assertThat(OutboundGuard.normal("note#1")).isEqualTo("note");
    // Without a scheme there is nothing to put in lower case or to cut a slash from.
    assertThat(OutboundGuard.normal("//Host.example/a/")).isEqualTo("//Host.example/a/");
  }
}
