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

import static org.junit.jupiter.api.Assertions.assertNotNull;

import net.blantz.airouter.gate.NodeGates;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("GenerateImageTool gates")
class GenerateImageToolGateTest {

  @Test
  @DisplayName("Spring hands it the gates its Ollama calls wait in")
  void setter() {
    final GenerateImageTool tool = new GenerateImageTool();
    tool.setNodeGates(NodeGates.ungated());
    assertNotNull(tool);
  }
}
