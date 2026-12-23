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
package net.blantz.airouter.rag;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("RagScope")
class RagScopeTest {

  private final ObjectMapper mapper = new ObjectMapper();
  private final RagScope scope = new RagScope();

  private JsonNode json(String text) throws Exception {
    return mapper.readTree(text);
  }

  @Test
  @DisplayName("reads an array or a comma string, leaving out malformed names")
  void sourcesOf() throws Exception {
    assertAll(
        () ->
            assertEquals(
                Set.of("baeldung", "memory-alpha"),
                RagScope.sourcesOf(json("[\"baeldung\", \" memory-alpha \", 3, \"../x\"]"))),
        () -> assertEquals(Set.of("a", "b"), RagScope.sourcesOf(json("\"a, b,,\""))),
        () -> assertTrue(RagScope.sourcesOf(json("{\"a\":1}")).isEmpty()),
        () -> assertTrue(RagScope.sourcesOf(null).isEmpty()));
    StringBuilder many = new StringBuilder("\"");
    for (int i = 0; i < 60; i++) many.append("s").append(i).append(',');
    assertEquals(RagScope.MAX_SOURCES, RagScope.sourcesOf(json(many + "\"")).size());
  }

  @Test
  @DisplayName("holds a session's sources while its requests run")
  void scope() throws Exception {
    assertFalse(scope.set("s", json("[]")));
    assertFalse(scope.set(null, json("[\"a\"]")));
    assertTrue(scope.set("s", json("[\"a\"]")));
    assertTrue(scope.set("s", json("\"b\"")));
    assertEquals(Set.of("b"), scope.sourcesFor("s:critic1"));
    scope.clear("s");
    assertEquals(Set.of("b"), scope.sourcesFor("s"));
    scope.clear("s");
    assertEquals(Set.of(), scope.sourcesFor("s"));
    assertEquals(Set.of(), scope.sourcesFor(null));
  }

  @Test
  @DisplayName("an object's text values aren't sources; the result can be added to")
  void objectAndMutable() throws Exception {
    assertTrue(RagScope.sourcesOf(json("{\"a\":\"b\"}")).isEmpty());
    assertTrue(RagScope.sourcesOf(json("[{\"a\":\"b\"}]")).isEmpty());
    final Set<String> none = RagScope.sourcesOf(null);
    none.add("x");
    assertEquals(Set.of("x"), none);
  }
}
