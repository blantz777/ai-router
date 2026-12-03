package com.lantz.airouter.code;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lantz.airouter.config.RerankerConfig;
import com.lantz.airouter.rag.TeiScoringModel;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import io.qdrant.client.PointIdFactory;
import io.qdrant.client.grpc.Points.ScoredPoint;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

@DisplayName("CodeSearchService (edge cases)")
class CodeSearchServiceMutationTest {

  private final CodeIndexStore store = mock(CodeIndexStore.class);
  private final EmbeddingModel model = mock(EmbeddingModel.class);
  private final CodeRepos repos = new CodeRepos(noRoots());

  private static CodeSearchProperties noRoots() {
    final CodeSearchProperties props = new CodeSearchProperties();
    props.setRoots(List.of());
    return props;
  }

  @BeforeEach
  void setUp() {
    when(model.embed(org.mockito.ArgumentMatchers.anyString()))
        .thenReturn(Response.from(Embedding.from(new float[] {1f})));
  }

  private CodeSearchService service(
      final TeiScoringModel reranker, final int candidates, final int maxDocHits) {
    return new CodeSearchService(
        store, repos, CodeEmbedder.of(model), reranker, candidates, maxDocHits);
  }

  private void vectorHits(final ScoredPoint... points) throws Exception {
    when(store.search(any(), anyInt(), anyDouble(), any(), anyBoolean()))
        .thenReturn(List.of(points));
  }

  private static List<String> symbols(final List<CodeSearchService.CodeHit> hits) {
    return hits.stream().map(CodeSearchService.CodeHit::symbol).toList();
  }

  @Test
  @DisplayName("a negative max-doc-hits leaves Markdown hits where they are")
  void noDocCap() throws Exception {
    vectorHits(CodeSearchServiceTest.doc(0.9f, "d1"), CodeSearchServiceTest.point(0.8f, "c1"));
    assertEquals(List.of("d1", "c1"), symbols(service(null, 2, -1).search("q", null, false, 2, 0)));
  }

  @Test
  @DisplayName("context without a reranker uses the vector bar, not the rerank bar")
  void vectorBar() throws Exception {
    vectorHits(CodeSearchServiceTest.point(0.9f, "a"), CodeSearchServiceTest.point(0.3f, "b"));
    assertEquals(
        List.of("a"), symbols(service(null, 2, -1).contextSearch("q", null, 4, 0, 0.5, 0.0)));
  }

  @Test
  @DisplayName("a hit scoring exactly the bar clears it")
  void barIsInclusive() throws Exception {
    vectorHits(CodeSearchServiceTest.point(0.9f, "a"), CodeSearchServiceTest.point(0.8f, "b"));
    final TeiScoringModel reranker = mock(TeiScoringModel.class);
    when(reranker.scoreAll(anyList(), eq("q"))).thenReturn(List.of(0.5, 0.4));
    assertEquals(
        List.of("a"), symbols(service(reranker, 2, -1).contextSearch("q", null, 4, 0, 0.9, 0.5)));
  }

  @Test
  @DisplayName("points with numeric ids stay distinct")
  void numericIds() throws Exception {
    vectorHits(
        ScoredPoint.newBuilder()
            .setId(PointIdFactory.id(7))
            .setScore(0.9f)
            .putAllPayload(CodeSearchServiceTest.payload("seven"))
            .build(),
        ScoredPoint.newBuilder()
            .setId(PointIdFactory.id(8))
            .setScore(0.8f)
            .putAllPayload(CodeSearchServiceTest.payload("eight"))
            .build());
    assertEquals(
        List.of("seven", "eight"), symbols(service(null, 2, -1).search("q", null, false, 2, 0)));
  }

  @Test
  @DisplayName("the reranker sees only the first rerank-candidates of the fused list")
  void rerankOnlyTheCandidates() throws Exception {
    vectorHits(CodeSearchServiceTest.point(0.9f, "a"), CodeSearchServiceTest.point(0.8f, "b"));
    final CodeKeywordIndex keywords = mock(CodeKeywordIndex.class);
    when(keywords.search("q", 2, null, false))
        .thenReturn(
            List.of(
                new CodeKeywordIndex.Match("k1", 3, CodeSearchServiceTest.payload("c")),
                new CodeKeywordIndex.Match("k2", 2, CodeSearchServiceTest.payload("d"))));
    final TeiScoringModel reranker = mock(TeiScoringModel.class);
    when(reranker.scoreAll(anyList(), eq("q"))).thenReturn(List.of(0.1, 0.9));
    final CodeSearchService service = service(reranker, 2, -1);
    service.setKeywordIndex(keywords);
    final List<CodeSearchService.CodeHit> hits = service.search("q", null, false, 2, 0);
    assertEquals(2, hits.size());
    @SuppressWarnings("unchecked")
    final ArgumentCaptor<List<TextSegment>> segments = ArgumentCaptor.forClass(List.class);
    verify(reranker).scoreAll(segments.capture(), eq("q"));
    assertEquals(2, segments.getValue().size());
  }

  @Test
  @DisplayName("an enabled reranker without a URL is none")
  void rerankerWithoutUrl() {
    final RerankerConfig config = new RerankerConfig();
    config.setEnabled(true);
    config.setBaseUrl(null);
    assertNull(CodeSearchService.reranker(config));
  }

  @Test
  @DisplayName("markdown: numbered headings, no empty summary or layer, tests listed, 6 in full")
  void markdown() {
    final CodeGraph.FileInfo file =
        new CodeGraph.FileInfo(
            "", "", List.of("a/1", "a/2", "a/3", "a/4", "a/5", "a/6"), List.of(), List.of("T"));
    final CodeSearchService.CodeHit first =
        new CodeSearchService.CodeHit(
            0.5, "r", "A.java", "java", "method", "A.a()", 1, 2, "", "x", file);
    final CodeSearchService.CodeHit second =
        new CodeSearchService.CodeHit(
            0.25, "r", "B.java", "java", "method", "B.b()", 3, 4, "", "y", CodeGraph.FileInfo.NONE);
    final String nl = System.lineSeparator();
    assertEquals(
        "### 1. r/A.java:1-2 — A.a() (score 0.50)"
            + nl
            + "- Uses: 1, 2, 3, 4, 5, 6\n"
            + "- Tests: T\n"
            + "```java\nx\n```\n\n"
            + "### 2. r/B.java:3-4 — B.b() (score 0.25)"
            + nl
            + "```java\ny\n```",
        CodeSearchService.markdown("q", List.of(first, second)));
  }
}
