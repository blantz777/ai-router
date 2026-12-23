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

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import java.util.List;

/**
 * The model code search embeds with (cluster-build#26): the router's in-process MiniLM, or a model
 * served on the reranker service's {@code /embed} ({@link TeiEmbedder}).
 */
public interface CodeEmbedder {

  /**
   * Embeds texts, one vector per text in order.
   *
   * @param texts the texts
   * @return their vectors
   */
  List<float[]> embedAll(List<String> texts);

  /**
   * Embeds a question: the query prefix, then the question.
   *
   * @param question what to look for
   * @return its vector
   */
  float[] embedQuery(String question);

  /**
   * The vector size.
   *
   * @return the dimension
   */
  int dimension();

  /**
   * Wraps a LangChain4j embedding model (the router's MiniLM), with no query prefix.
   *
   * @param model the model
   * @return the embedder
   */
  static CodeEmbedder of(final EmbeddingModel model) {
    return new CodeEmbedder() {
      @Override
      public List<float[]> embedAll(final List<String> texts) {
        return model.embedAll(texts.stream().map(TextSegment::from).toList()).content().stream()
            .map(Embedding::vector)
            .toList();
      }

      @Override
      public float[] embedQuery(final String question) {
        return model.embed(question).content().vector();
      }

      @Override
      public int dimension() {
        return model.dimension();
      }
    };
  }
}
