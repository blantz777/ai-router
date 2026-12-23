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
package net.blantz.airouter.memory;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import net.blantz.airouter.code.CodeSearchAccess;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

@DisplayName("DurableMemoryController")
class DurableMemoryControllerTest {

  private final DurableMemory memory = mock(DurableMemory.class);
  private final CodeSearchAccess access = mock(CodeSearchAccess.class);
  private final HttpServletRequest request = mock(HttpServletRequest.class);

  @SuppressWarnings("unchecked")
  private DurableMemoryController controller(DurableMemory m) {
    ObjectProvider<DurableMemory> provider = mock(ObjectProvider.class);
    when(provider.getIfAvailable()).thenReturn(m);
    when(provider.getObject()).thenReturn(m);
    return new DurableMemoryController(provider, access);
  }

  @Test
  @DisplayName("this host lists, adds and deletes; a blank fact is 400; a missing one 404")
  void allowed() {
    when(request.getRemoteAddr()).thenReturn("127.0.0.1");
    when(access.allowed("127.0.0.1")).thenReturn(true);
    DurableMemory.Fact fact = new DurableMemory.Fact("1", "x", "t");
    when(memory.all()).thenReturn(List.of(fact));
    when(memory.add("x")).thenReturn(fact);
    when(memory.add(" ")).thenThrow(new IllegalArgumentException("nothing to remember"));
    when(memory.delete("1")).thenReturn(true);
    DurableMemoryController c = controller(memory);
    assertEquals(List.of(fact), c.list(request).getBody());
    assertEquals(fact, c.add(Map.of("text", "x"), request).getBody());
    assertEquals(400, c.add(Map.of("text", " "), request).getStatusCode().value());
    assertEquals(204, c.delete("1", request).getStatusCode().value());
    assertEquals(404, c.delete("2", request).getStatusCode().value());
    assertEquals("/memory.html", c.page().getHeaders().getFirst("Location"));
  }

  @Test
  @DisplayName("another host gets 403; with memory off, 404")
  void refused() {
    when(request.getRemoteAddr()).thenReturn("10.0.0.9");
    assertEquals(403, controller(memory).list(request).getStatusCode().value());
    when(access.allowed("10.0.0.9")).thenReturn(true);
    assertEquals(404, controller(null).list(request).getStatusCode().value());
    assertEquals(404, controller(null).add(Map.of(), request).getStatusCode().value());
    assertEquals(404, controller(null).delete("1", request).getStatusCode().value());
  }
}
