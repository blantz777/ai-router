package com.lantz.airouter.code;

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
