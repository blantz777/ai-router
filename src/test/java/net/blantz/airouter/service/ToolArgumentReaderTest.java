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
package net.blantz.airouter.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import java.util.List;
import java.util.Optional;
import net.blantz.mcp.api.ToolDefinition;
import net.blantz.mcp.api.ToolParameter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

@DisplayName("ToolArgumentReader")
class ToolArgumentReaderTest {

  private static final List<ToolParameter> PARAMETERS =
      List.of(
          new ToolParameter("location", "City name"),
          new ToolParameter("days", "How many days", true));

  private final ChatModel model = mock(ChatModel.class);
  private final ToolArgumentReader reader = new ToolArgumentReader(model);

  private static ToolDefinition tool(final List<ToolParameter> parameters) {
    return new ToolDefinition(
        "get_weather_forecast", "A forecast", parameters, p -> true, (a, k) -> null, "mcpsample");
  }

  private static String json(final Optional<ObjectNode> args) {
    return args.map(ObjectNode::toString).orElse("none");
  }

  private void modelSays(final String text) {
    when(model.chat(any(ChatMessage.class), any(ChatMessage.class)))
        .thenReturn(ChatResponse.builder().aiMessage(AiMessage.from(text)).build());
  }

  @Test
  @DisplayName("asks the model with the tool's parameters and the text, and returns its object")
  void reads() {
    modelSays("{\"location\":\"Boston, MA\"}");

    final Optional<ObjectNode> args = reader.read(tool(PARAMETERS), "check Boston for my picnic");

    assertEquals("{\"location\":\"Boston, MA\"}", json(args));
    final ArgumentCaptor<ChatMessage> system = ArgumentCaptor.forClass(ChatMessage.class);
    final ArgumentCaptor<ChatMessage> user = ArgumentCaptor.forClass(ChatMessage.class);
    org.mockito.Mockito.verify(model).chat(system.capture(), user.capture());
    assertEquals(ToolArgumentReader.SYSTEM, ((SystemMessage) system.getValue()).text());
    assertEquals(
        "Tool: get_weather_forecast -- A forecast\nParameters:\n- location (required): City name\n"
            + "- days (optional): How many days\n\nThe user's text:\n<<<\ncheck Boston for my"
            + " picnic\n>>>",
        ((UserMessage) user.getValue()).singleText());
  }

  @Test
  @DisplayName("a failed model call, or a tool with no parameters, gives no arguments")
  void noAnswer() {
    when(model.chat(any(ChatMessage.class), any(ChatMessage.class)))
        .thenThrow(new IllegalStateException("node down"));
    assertEquals(Optional.empty(), reader.read(tool(PARAMETERS), "x"));

    final ChatModel unused = mock(ChatModel.class);
    assertEquals(Optional.empty(), new ToolArgumentReader(unused).read(tool(List.of()), "x"));
    verifyNoInteractions(unused);
  }

  @Test
  @DisplayName("the text shown to the model is cut at the limit, not one character before")
  void cutsTheText() {
    final String atLimit = "a".repeat(ToolArgumentReader.MAX_TEXT);
    assertTrue(
        ToolArgumentReader.question(tool(PARAMETERS), atLimit)
            .endsWith("<<<\n" + atLimit + "\n>>>"));
    assertTrue(
        ToolArgumentReader.question(tool(PARAMETERS), atLimit + "b")
            .endsWith("<<<\n" + atLimit + "\n>>>"));
  }

  @Test
  @DisplayName("the object is found inside a code fence or other words")
  void findsTheObject() {
    assertEquals(
        "{\"location\":\"Boston\"}",
        json(ToolArgumentReader.parse(PARAMETERS, "```json\n{\"location\": \"Boston\"}\n```")));
    assertEquals(
        "{\"location\":\"Boston\"}",
        json(ToolArgumentReader.parse(PARAMETERS, "Here: { \"location\" : \" Boston \" } done")));
    assertEquals(
        "{\"location\":\"Boston\"}",
        json(ToolArgumentReader.parse(PARAMETERS, "{\"location\":\"Boston\"}")));
  }

  @Test
  @DisplayName("only the tool's own parameters are kept; a number is kept as text")
  void keepsOnlyParameters() {
    assertEquals(
        "{\"location\":\"Boston\",\"days\":\"3\"}",
        json(
            ToolArgumentReader.parse(
                PARAMETERS, "{\"location\":\"Boston\",\"days\":3,\"ref\":\"x:master\"}")));
  }

  @Test
  @DisplayName("no object, a broken one, or a missing required parameter is no answer")
  void unusable() {
    assertEquals("none", json(ToolArgumentReader.parse(PARAMETERS, null)));
    assertEquals("none", json(ToolArgumentReader.parse(PARAMETERS, "I can't tell.")));
    assertEquals("none", json(ToolArgumentReader.parse(PARAMETERS, "} {")));
    assertEquals("none", json(ToolArgumentReader.parse(PARAMETERS, "{\"location\": ")));
    assertEquals("none", json(ToolArgumentReader.parse(PARAMETERS, "{location: Boston}")));
    assertEquals("none", json(ToolArgumentReader.parse(PARAMETERS, "{\"days\":\"3\"}")));
    assertEquals("none", json(ToolArgumentReader.parse(PARAMETERS, "{\"location\":\"  \"}")));
    assertEquals("none", json(ToolArgumentReader.parse(PARAMETERS, "{\"location\":null}")));
    assertEquals(
        "none", json(ToolArgumentReader.parse(PARAMETERS, "{\"location\":{\"city\":\"Boston\"}}")));
    assertEquals("none", json(ToolArgumentReader.parse(PARAMETERS, "{\"location\":[\"Boston\"]}")));
  }

  @Test
  @DisplayName("a value longer than a phrase is dropped: required, no answer; optional, left out")
  void longValues() {
    final String atLimit = "a".repeat(ToolArgumentReader.MAX_VALUE);
    assertEquals(
        "{\"location\":\"" + atLimit + "\"}",
        json(ToolArgumentReader.parse(PARAMETERS, "{\"location\":\"" + atLimit + "\"}")));
    assertEquals(
        "none", json(ToolArgumentReader.parse(PARAMETERS, "{\"location\":\"" + atLimit + "b\"}")));
    assertEquals(
        "{\"location\":\"Boston\"}",
        json(
            ToolArgumentReader.parse(
                PARAMETERS, "{\"location\":\"Boston\",\"days\":\"" + atLimit + "b\"}")));
  }

  @Test
  @DisplayName(
      "a word that names nothing is no value, whatever its case; inside a phrase it is fine")
  void wordsThatNameNothing() {
    assertEquals("none", json(ToolArgumentReader.parse(PARAMETERS, "{\"location\":\"today\"}")));
    assertEquals("none", json(ToolArgumentReader.parse(PARAMETERS, "{\"location\":\" Here \"}")));
    assertEquals("none", json(ToolArgumentReader.parse(PARAMETERS, "{\"location\":\"N/A\"}")));
    assertEquals(
        "none", json(ToolArgumentReader.parse(PARAMETERS, "{\"location\":\"Current Location\"}")));
    assertEquals(
        "none", json(ToolArgumentReader.parse(PARAMETERS, "{\"location\":\"my location\"}")));
    assertEquals(
        "none",
        json(ToolArgumentReader.parse(PARAMETERS, "{\"location\":\"the user's location\"}")));
    assertEquals(
        "{\"location\":\"Boston\"}",
        json(
            ToolArgumentReader.parse(
                PARAMETERS, "{\"location\":\"Boston\",\"days\":\"tomorrow\"}")));
    assertEquals(
        "{\"location\":\"Here Be Dragons Pub\"}",
        json(ToolArgumentReader.parse(PARAMETERS, "{\"location\":\"Here Be Dragons Pub\"}")));
  }

  @Test
  @DisplayName("a value of punctuation alone is no value; one letter or digit is enough")
  void punctuationAlone() {
    assertEquals("none", json(ToolArgumentReader.parse(PARAMETERS, "{\"location\":\"{}\"}")));
    assertEquals("none", json(ToolArgumentReader.parse(PARAMETERS, "{\"location\":\"?\"}")));
    assertEquals(
        "{\"location\":\"A\"}", json(ToolArgumentReader.parse(PARAMETERS, "{\"location\":\"A\"}")));
    assertEquals(
        "{\"location\":\"7\"}", json(ToolArgumentReader.parse(PARAMETERS, "{\"location\":\"7\"}")));
    assertEquals(
        "{\"location\":\"\u6771\u4eac\"}",
        json(ToolArgumentReader.parse(PARAMETERS, "{\"location\":\"\u6771\u4eac\"}")));
  }

  @Test
  @DisplayName("a tool whose parameters are all optional and all absent gets no arguments")
  void allOptionalAndAbsent() {
    assertEquals(
        "none",
        json(
            ToolArgumentReader.parse(
                List.of(new ToolParameter("days", "How many days", true)), "{}")));
  }

  @Test
  @DisplayName("with a spare parameter, an answer that names nothing is an empty object")
  void spareParameter() {
    assertEquals("{}", json(ToolArgumentReader.parse(PARAMETERS, "{}", "location")));
    assertEquals("{}", json(ToolArgumentReader.parse(PARAMETERS, "{no_input}", "location")));
    assertEquals("{}", json(ToolArgumentReader.parse(PARAMETERS, "no idea", "location")));
    assertEquals("{}", json(ToolArgumentReader.parse(PARAMETERS, null, "location")));
    assertEquals(
        "{}", json(ToolArgumentReader.parse(PARAMETERS, "{\"location\":\"today\"}", "location")));
    assertEquals(
        "{\"days\":\"3\"}",
        json(ToolArgumentReader.parse(PARAMETERS, "{\"days\":\"3\"}", "location")));
    assertEquals(
        "{\"location\":\"Boston\"}",
        json(ToolArgumentReader.parse(PARAMETERS, "{\"location\":\"Boston\"}", "location")));
  }

  @Test
  @DisplayName("a required parameter other than the spare one must still be there")
  void spareIsOnlyOne() {
    final List<ToolParameter> two =
        List.of(new ToolParameter("location", "City"), new ToolParameter("date", "Day"));
    assertEquals("none", json(ToolArgumentReader.parse(two, "{}", "location")));
    assertEquals(
        "{\"date\":\"Friday\"}",
        json(ToolArgumentReader.parse(two, "{\"date\":\"Friday\"}", "location")));
    assertEquals("none", json(ToolArgumentReader.parse(two, "{\"date\":\"Friday\"}", null)));
    assertEquals("none", json(ToolArgumentReader.parse(two, "no idea", null)));
  }

  @Test
  @DisplayName("read passes the spare parameter on; a failed call is still no answer")
  void readWithSpare() {
    modelSays("{no_input}");
    assertEquals("{}", json(reader.read(tool(PARAMETERS), "coat today?", "location")));
    assertEquals("none", json(reader.read(tool(PARAMETERS), "coat today?")));
    when(model.chat(any(ChatMessage.class), any(ChatMessage.class)))
        .thenThrow(new IllegalStateException("down"));
    assertEquals("none", json(reader.read(tool(PARAMETERS), "coat today?", "location")));
  }
}
