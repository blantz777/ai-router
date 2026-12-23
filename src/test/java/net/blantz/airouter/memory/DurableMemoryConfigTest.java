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

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@DisplayName("DurableMemoryConfig")
class DurableMemoryConfigTest {

  @TempDir Path dir;

  @Test
  @DisplayName("builds an empty store on the configured file")
  void durableMemory() {
    final DurableMemory memory =
        new DurableMemoryConfig()
            .durableMemory(
                mock(AllMiniLmL6V2EmbeddingModel.class),
                dir.resolve("facts.json").toString(),
                500,
                3,
                0.45,
                0.6,
                500);
    assertTrue(memory.all().isEmpty());
  }
}
