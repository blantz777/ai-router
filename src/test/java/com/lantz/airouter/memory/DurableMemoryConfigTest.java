package com.lantz.airouter.memory;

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
