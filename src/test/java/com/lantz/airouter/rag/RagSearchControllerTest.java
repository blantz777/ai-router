package com.lantz.airouter.rag;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.lantz.airouter.config.QdrantConfig;
import com.lantz.airouter.config.RerankerConfig;
import com.lantz.rag.QdrantSearcher;
import com.lantz.rag.ScoredSegment;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import io.qdrant.client.QdrantClient;
import java.util.List;
import java.util.Map;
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
}
