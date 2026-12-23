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
package net.blantz.airouter.code;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import dev.langchain4j.model.output.Response;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("CodeSearchBeans and CodeEmbedder.of")
class CodeSearchBeansTest {

  private final AllMiniLmL6V2EmbeddingModel minilm = mock(AllMiniLmL6V2EmbeddingModel.class);
  private final CodeSearchBeans beans = new CodeSearchBeans();

  @Test
  @DisplayName("a blank or missing embedder URL embeds with MiniLM; a URL with the service")
  void embedder() {
    final CodeSearchProperties props = new CodeSearchProperties();
    when(minilm.dimension()).thenReturn(384);
    assertEquals(384, beans.codeEmbedder(props, minilm).dimension());
    props.getEmbedder().setUrl("  ");
    assertEquals(384, beans.codeEmbedder(props, minilm).dimension());
    props.getEmbedder().setUrl(null);
    assertEquals(384, beans.codeEmbedder(props, minilm).dimension());
    props.getEmbedder().setUrl(" http://localhost:8090 ");
    assertInstanceOf(TeiEmbedder.class, beans.codeEmbedder(props, minilm));
    assertNotNull(beans.codeKeywordIndex(mock(CodeIndexStore.class)));
  }

  @Test
  @DisplayName("CodeEmbedder.of embeds texts and questions with the wrapped model")
  void wrapsModel() {
    when(minilm.embedAll(anyList()))
        .thenReturn(
            Response.from(
                List.of(Embedding.from(new float[] {1f}), Embedding.from(new float[] {2f}))));
    when(minilm.embed("q")).thenReturn(Response.from(Embedding.from(new float[] {3f})));
    final CodeEmbedder embedder = CodeEmbedder.of(minilm);
    final List<float[]> all = embedder.embedAll(List.of("a", "b"));
    assertArrayEquals(new float[] {2f}, all.get(1));
    assertArrayEquals(new float[] {3f}, embedder.embedQuery("q"));
  }
}
