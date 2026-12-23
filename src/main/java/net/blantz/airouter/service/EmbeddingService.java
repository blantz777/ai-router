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
package net.blantz.airouter.service;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import java.util.ArrayList;
import java.util.List;
import net.blantz.protocol.backend.EmbeddingBackend;
import net.blantz.protocol.backend.Embeddings;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Embeddings for {@code POST /v1/embeddings}, {@code /api/embed} and {@code /api/embeddings}: the
 * router's in-process AllMiniLmL6V2 model (384-dim, cosine), the one RAG and ingest-watcher use for
 * {@code documents_v2} — so a client's vectors are comparable with the collection's. Every request
 * uses it whatever model the client names; the response names the real model.
 */
@Component
public class EmbeddingService implements EmbeddingBackend {

  /** The model name the responses report. */
  static final String MODEL = "all-minilm-l6-v2";

  private final EmbeddingModel model;
  private final int maxInputs;

  /**
   * Creates the service.
   *
   * @param model the shared embedding model
   * @param maxInputs the most inputs one request may send ({@code cluster.embeddings.max-inputs})
   */
  public EmbeddingService(
      final EmbeddingModel model,
      @Value("${cluster.embeddings.max-inputs:512}") final int maxInputs) {
    this.model = model;
    this.maxInputs = maxInputs;
  }

  @Override
  public Embeddings embed(final String requestedModel, final List<String> inputs) {
    if (inputs.size() > maxInputs) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "At most " + maxInputs + " inputs per request");
    }
    final List<TextSegment> segments = new ArrayList<>(inputs.size());
    for (final String input : inputs) {
      if (input.isBlank()) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Inputs must not be blank");
      }
      segments.add(TextSegment.from(input));
    }
    final Response<List<Embedding>> response = model.embedAll(segments);
    final List<float[]> vectors = new ArrayList<>(segments.size());
    for (final Embedding embedding : response.content()) vectors.add(embedding.vector());
    final Integer tokens =
        response.tokenUsage() == null ? null : response.tokenUsage().inputTokenCount();
    return new Embeddings(MODEL, vectors, tokens == null ? 0 : tokens);
  }
}
