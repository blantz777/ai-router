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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import java.util.List;
import net.blantz.protocol.backend.Embeddings;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

@DisplayName("EmbeddingService")
class EmbeddingServiceTest {

  private final EmbeddingModel model = mock(EmbeddingModel.class);
  private final EmbeddingService service = new EmbeddingService(model, 2);

  @Test
  @DisplayName("embeds every input in order and reports the real model and token count")
  void embeds() {
    when(model.embedAll(anyList()))
        .thenReturn(
            Response.from(
                List.of(Embedding.from(new float[] {1f, 0f}), Embedding.from(new float[] {0f, 1f})),
                new TokenUsage(9)));
    final Embeddings result = service.embed("text-embedding-3-small", List.of("a", "b"));
    assertAll(
        () -> assertEquals(EmbeddingService.MODEL, result.model()),
        () -> assertEquals(9, result.promptTokens()),
        () -> assertArrayEquals(new float[] {0f, 1f}, result.vectors().get(1)));
  }

  @Test
  @DisplayName("an unknown token count is 0")
  void noTokenUsage() {
    when(model.embedAll(anyList()))
        .thenReturn(Response.from(List.of(Embedding.from(new float[] {1f}))));
    assertEquals(0, service.embed("", List.of("a")).promptTokens());
    when(model.embedAll(anyList()))
        .thenReturn(Response.from(List.of(Embedding.from(new float[] {1f})), new TokenUsage()));
    assertEquals(0, service.embed("", List.of("a")).promptTokens());
  }

  @Test
  @DisplayName("too many inputs, or a blank one, is a 400 before the model runs")
  void rejects() {
    assertAll(
        () ->
            assertEquals(
                400,
                assertThrows(
                        ResponseStatusException.class,
                        () -> service.embed("", List.of("a", "b", "c")))
                    .getStatusCode()
                    .value()),
        () ->
            assertEquals(
                400,
                assertThrows(
                        ResponseStatusException.class, () -> service.embed("", List.of("a", " ")))
                    .getStatusCode()
                    .value()));
    verify(model, never()).embedAll(anyList());
  }
}
