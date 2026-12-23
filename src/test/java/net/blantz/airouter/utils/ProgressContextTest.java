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

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("ProgressContext")
class ProgressContextTest {

  @AfterEach
  void tearDown() {
    // Ensure no sink leaks across tests on this thread.
    ProgressContext.clear();
  }

  @Test
  @DisplayName("isSet returns false and get returns a no-op when nothing is bound")
  void noSinkBound() {
    ProgressContext.clear();
    assertFalse(ProgressContext.isSet());
    Consumer<String> sink = ProgressContext.get();
    assertNotNull(sink);
    // The no-op consumer must accept input without throwing and without side effects.
    assertDoesNotThrow(() -> sink.accept("ignored"));
  }

  @Test
  @DisplayName("set binds a sink: isSet becomes true and get returns the bound consumer")
  void setBindsSink() {
    List<String> captured = new ArrayList<>();
    ProgressContext.set(captured::add);

    assertTrue(ProgressContext.isSet());
    ProgressContext.get().accept("progress 1");
    ProgressContext.get().accept("progress 2");

    assertEquals(List.of("progress 1", "progress 2"), captured);
  }

  @Test
  @DisplayName("clear removes the sink so isSet returns false and get reverts to no-op")
  void clearRemovesSink() {
    List<String> captured = new ArrayList<>();
    ProgressContext.set(captured::add);
    assertTrue(ProgressContext.isSet());

    ProgressContext.clear();

    assertFalse(ProgressContext.isSet());
    // After clear, the returned consumer is the no-op and must not append to the old list.
    ProgressContext.get().accept("after clear");
    assertTrue(captured.isEmpty());
  }

  @Test
  @DisplayName("sink is thread-local: a child thread sees no sink set by the parent")
  void sinkIsThreadLocal() throws Exception {
    List<String> parentCaptured = new ArrayList<>();
    ProgressContext.set(parentCaptured::add);

    boolean[] childSawSink = {true};
    Thread child =
        new Thread(
            () -> {
              childSawSink[0] = ProgressContext.isSet();
              // Child's get() must be the no-op since nothing was bound on this thread.
              ProgressContext.get().accept("from child");
            });
    child.start();
    child.join();

    assertAll(
        () -> assertFalse(childSawSink[0], "child thread must not inherit parent's sink"),
        () -> assertTrue(parentCaptured.isEmpty(), "child writes must not reach parent's sink"),
        () -> assertTrue(ProgressContext.isSet(), "parent still has its sink"));
  }
}
