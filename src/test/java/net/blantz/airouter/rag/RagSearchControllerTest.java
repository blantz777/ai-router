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
package net.blantz.airouter.rag;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import io.qdrant.client.QdrantClient;
import java.util.List;
import java.util.Map;
import net.blantz.airouter.config.QdrantConfig;
import net.blantz.airouter.config.RerankerConfig;
import net.blantz.rag.QdrantSearcher;
import net.blantz.rag.ScoredSegment;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

@DisplayName("RagSearchController")
class RagSearchControllerTest {

  private final QdrantSearcher searcher = mock(QdrantSearcher.class);
  private final TeiScoringModel reranker = mock(TeiScoringModel.class);

  private static ScoredSegment seg(final String path, final float score) {
    return new ScoredSegment(
        score,
        TextSegment.from("text " + path, Metadata.from(Map.of("path", path, "source", "s"))));
  }

  private static MockHttpServletRequest from(final String address) {
    final MockHttpServletRequest r = new MockHttpServletRequest();
    r.setRemoteAddr(address);
    return r;
  }

  @Test
  @DisplayName("both orders, clamped to the limit, from this host only")
  @SuppressWarnings("unchecked")
  void search() throws Exception {
    when(searcher.search("q", 50, 0f)).thenReturn(List.of(seg("a.md", 0.9f), seg("b.md", 0.8f)));
    when(reranker.scoreAll(anyList(), eq("q"))).thenReturn(List.of(0.1, 0.7));
    final RagSearchController c = new RagSearchController(searcher, reranker);
    final Map<String, Object> body = c.search("q", 500, from("127.0.0.1")).getBody();
    final List<RagSearchController.Hit> vector = (List<RagSearchController.Hit>) body.get("vector");
    final List<RagSearchController.Hit> reranked =
        (List<RagSearchController.Hit>) body.get("reranked");
    assertEquals("a.md", vector.get(0).path());
    assertEquals("s", vector.get(0).source());
    assertEquals("b.md", reranked.get(0).path());
    assertEquals(403, c.search("q", 5, from("10.255.255.254")).getStatusCode().value());
  }

  @Test
  @DisplayName("no reranker, a failing one, or no hits: reranked is null")
  @SuppressWarnings("unchecked")
  void noRerank() throws Exception {
    when(searcher.search(anyString(), eq(1), eq(0f)))
        .thenReturn(List.of(new ScoredSegment(0.5f, TextSegment.from("no metadata"))));
    assertNull(
        new RagSearchController(searcher, null)
            .search("q", 0, from("127.0.0.1"))
            .getBody()
            .get("reranked"));
    when(reranker.scoreAll(anyList(), anyString()))
        .thenThrow(new TeiScoringModel.Unavailable("down", null));
    final Map<String, Object> body =
        new RagSearchController(searcher, reranker).search("q", 1, from("127.0.0.1")).getBody();
    assertNull(body.get("reranked"));
    assertEquals("", ((List<RagSearchController.Hit>) body.get("vector")).get(0).path());
    when(searcher.search(anyString(), eq(2), eq(0f))).thenReturn(List.of());
    assertNull(
        new RagSearchController(searcher, reranker)
            .search("q", 2, from("127.0.0.1"))
            .getBody()
            .get("reranked"));
  }

  @Test
  @DisplayName("the Spring constructor builds the reranker only when it's on")
  void springConstructor() {
    final QdrantConfig qdrant = new QdrantConfig();
    final RerankerConfig off = new RerankerConfig();
    assertNotNull(
        new RagSearchController(
            mock(QdrantClient.class), mock(AllMiniLmL6V2EmbeddingModel.class), qdrant, off));
    final RerankerConfig on = new RerankerConfig();
    on.setEnabled(true);
    on.setBaseUrl("http://localhost:1");
    assertNotNull(
        new RagSearchController(
            mock(QdrantClient.class), mock(AllMiniLmL6V2EmbeddingModel.class), qdrant, on));
    on.setBaseUrl(" ");
    assertNotNull(
        new RagSearchController(
            mock(QdrantClient.class), mock(AllMiniLmL6V2EmbeddingModel.class), qdrant, on));
    on.setBaseUrl(null);
    assertNotNull(
        new RagSearchController(
            mock(QdrantClient.class), mock(AllMiniLmL6V2EmbeddingModel.class), qdrant, on));
  }

  @Test
  @DisplayName("a hit without a source has an empty one")
  @SuppressWarnings("unchecked")
  void noSource() throws Exception {
    when(searcher.search("q", 1, 0f))
        .thenReturn(
            List.of(
                new ScoredSegment(
                    0.5f, TextSegment.from("t", Metadata.from(Map.of("path", "p.md"))))));
    final List<RagSearchController.Hit> vector =
        (List<RagSearchController.Hit>)
            new RagSearchController(searcher, null)
                .search("q", 1, from("127.0.0.1"))
                .getBody()
                .get("vector");
    assertEquals(new RagSearchController.Hit("p.md", "", 0.5), vector.get(0));
  }

  @Test
  @DisplayName("no hits: the reranker isn't asked")
  void noHitsNoRerank() throws Exception {
    when(searcher.search("q", 3, 0f)).thenReturn(List.of());
    when(reranker.scoreAll(anyList(), anyString())).thenReturn(List.of());
    assertNull(
        new RagSearchController(searcher, reranker)
            .search("q", 3, from("127.0.0.1"))
            .getBody()
            .get("reranked"));
    org.mockito.Mockito.verifyNoInteractions(reranker);
  }

  @Test
  @DisplayName("the Spring constructor's reranker is used when it's on with a URL")
  @SuppressWarnings({"unchecked", "rawtypes"})
  void springConstructorReranks() throws Exception {
    final com.github.tomakehurst.wiremock.WireMockServer tei =
        new com.github.tomakehurst.wiremock.WireMockServer(
            com.github.tomakehurst.wiremock.core.WireMockConfiguration.options()
                .dynamicPort()
                .bindAddress(net.blantz.airouter.TestNet.LOOPBACK));
    tei.start();
    try {
      tei.stubFor(
          com.github.tomakehurst.wiremock.client.WireMock.post(
                  com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo("/rerank"))
              .willReturn(
                  com.github.tomakehurst.wiremock.client.WireMock.aResponse()
                      .withStatus(200)
                      .withBody("[{\"index\":0,\"score\":0.7}]")));
      final QdrantClient client = mock(QdrantClient.class);
      final AllMiniLmL6V2EmbeddingModel embedding = mock(AllMiniLmL6V2EmbeddingModel.class);
      when(embedding.embed(anyString()))
          .thenReturn(
              (dev.langchain4j.model.output.Response)
                  dev.langchain4j.model.output.Response.from(
                      dev.langchain4j.data.embedding.Embedding.from(new float[] {0.1f})));
      when(client.searchAsync(org.mockito.ArgumentMatchers.any()))
          .thenReturn(
              com.google.common.util.concurrent.Futures.immediateFuture(
                  List.of(
                      io.qdrant.client.grpc.Points.ScoredPoint.newBuilder()
                          .setScore(0.4f)
                          .putPayload(
                              net.blantz.rag.RagContract.TEXT_SEGMENT,
                              io.qdrant.client.ValueFactory.value("chunk"))
                          .putPayload("path", io.qdrant.client.ValueFactory.value("a.md"))
                          .build())));
      final QdrantConfig qdrant = new QdrantConfig();
      qdrant.setCollection("documents_v2");
      final RerankerConfig on = new RerankerConfig();
      on.setEnabled(true);
      on.setBaseUrl("http://" + net.blantz.airouter.TestNet.LOOPBACK + ":" + tei.port());
      final List<RagSearchController.Hit> reranked =
          (List<RagSearchController.Hit>)
              new RagSearchController(client, embedding, qdrant, on)
                  .search("q", 5, from("127.0.0.1"))
                  .getBody()
                  .get("reranked");
      assertEquals(List.of(new RagSearchController.Hit("a.md", "", 0.7)), reranked);
      final RerankerConfig blank = new RerankerConfig();
      blank.setEnabled(true);
      blank.setBaseUrl(" ");
      assertNull(
          new RagSearchController(client, embedding, qdrant, blank)
              .search("q", 5, from("127.0.0.1"))
              .getBody()
              .get("reranked"));
      final RerankerConfig off = new RerankerConfig();
      off.setBaseUrl(on.getBaseUrl());
      assertNull(
          new RagSearchController(client, embedding, qdrant, off)
              .search("q", 5, from("127.0.0.1"))
              .getBody()
              .get("reranked"));
    } finally {
      tei.stop();
    }
  }
}
