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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class MissingToolArgumentsExceptionTest {

  @Test
  void exposesToolNameAndParameters() {
    List<String> missing = new ArrayList<>(List.of("a", "b"));
    MissingToolArgumentsException e = new MissingToolArgumentsException("tool_x", missing);
    missing.clear();
    assertThat(e.toolName()).isEqualTo("tool_x");
    assertThat(e.missingParameters()).containsExactly("a", "b");
    assertThat(e.getMessage()).contains("'tool_x'").endsWith("a, b");
    assertThatThrownBy(() -> e.missingParameters().add("c"))
        .isInstanceOf(UnsupportedOperationException.class);
  }
}
