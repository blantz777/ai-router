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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.concurrent.ExecutionException;
import net.blantz.airouter.code.CodeSearchProperties;
import net.blantz.airouter.code.CodeSearchService;
import net.blantz.airouter.utils.ToolMode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("SearchCodeTool")
class SearchCodeToolTest {

  private final CodeSearchService search = mock(CodeSearchService.class);
  private final SearchCodeTool tool = new SearchCodeTool(search, new CodeSearchProperties());

  private static JsonNode args(final String json) throws Exception {
    return new ObjectMapper().readTree(json);
  }

  private String run(final String json) throws Exception {
    return tool.executor().execute(args(json), "k").get(0).path("text").asText();
  }

  @AfterEach
  void clearInterrupt() {
    Thread.interrupted();
  }

  @Test
  @DisplayName("declares an MCP-only tool with query required and three optional parameters")
  void declaration() {
    assertEquals("search_code", tool.name());
    assertTrue(tool.description().contains("source code"));
    assertEquals(ToolMode.MCP, tool.usage());
    assertFalse(tool.matcher().test("search my code"));
    assertEquals(
        List.of("query", "repo", "include_tests", "limit"),
        tool.parameters().stream().map(p -> p.name()).toList());
    assertFalse(tool.parameters().get(0).optional());
    assertTrue(tool.parameters().get(3).optional());
  }

  @Test
  @DisplayName("passes repo, tests and a clamped limit, and returns the Markdown")
  void runs() throws Exception {
    when(search.search("where", "Ai-router", true, 20, 0.2)).thenReturn(List.of());
    when(search.search("where", "", false, 8, 0.2)).thenReturn(List.of());
    assertEquals(
        "No code in the index matched: where",
        run("{\"query\":\"where\",\"repo\":\"Ai-router\",\"include_tests\":true,\"limit\":99}"));
    assertEquals("No code in the index matched: where", run("{\"query\":\"where\"}"));
  }

  @Test
  @DisplayName("a missing query is an error; failures and interrupts are reported as text")
  void failures() throws Exception {
    assertThrows(IllegalArgumentException.class, () -> run("{}"));
    when(search.search(any(), any(), anyBoolean(), anyInt(), anyDouble()))
        .thenThrow(new ExecutionException(new RuntimeException("qdrant down")))
        .thenThrow(new InterruptedException());
    assertTrue(run("{\"query\":\"x\"}").startsWith("Code search is unavailable:"));
    assertEquals("Code search was interrupted.", run("{\"query\":\"x\"}"));
    assertTrue(Thread.interrupted());
  }
}
