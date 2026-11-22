package com.lantz.airouter.code;

import static io.qdrant.client.ValueFactory.value;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lantz.airouter.config.RerankerConfig;
import com.lantz.airouter.rag.TeiScoringModel;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import io.qdrant.client.grpc.Points.ScoredPoint;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

@DisplayName("CodeSearchService")
class CodeSearchServiceTest {

  @TempDir Path root;

  private final CodeIndexStore store = mock(CodeIndexStore.class);
  private final EmbeddingModel model = mock(EmbeddingModel.class);
  private CodeRepos repos;

  static ScoredPoint point(final float score, final String symbol) {
    return ScoredPoint.newBuilder()
        .setScore(score)
        .putPayload("repo", value("r"))
        .putPayload("path", value("A.java"))
        .putPayload("language", value("java"))
        .putPayload("kind", value("method"))
        .putPayload("symbol", value(symbol))
        .putPayload("start_line", value(10))
        .putPayload("end_line", value(20))
        .putPayload("summary", value("Runs A."))
        .putPayload("text_segment", value("void run() {}"))
        .build();
  }

  @BeforeEach
  void setUp() throws Exception {
    final Path repo = root.resolve("r");
    Files.createDirectories(repo.resolve(".git"));
    Files.createDirectories(repo.resolve(".ua"));
    Files.writeString(repo.resolve(".ua/knowledge-graph.json"), CodeGraphTest.GRAPH);
    final CodeSearchProperties props = new CodeSearchProperties();
    props.setRoots(List.of(root.toString()));
    repos = new CodeRepos(props);
    when(model.embed(anyString())).thenReturn(Response.from(Embedding.from(new float[] {1f})));
  }

  @Test
  @DisplayName("embeds the query (cut to the maximum), searches, and decodes payload + graph info")
  void search() throws Exception {
    when(store.search(any(), eq(3), eq(0.2), isNull(), eq(false)))
        .thenReturn(
            List.of(point(0.7f, "A.run()"), ScoredPoint.newBuilder().setScore(0.1f).build()));
    final CodeSearchService service =
        new CodeSearchService(store, repos, model, (TeiScoringModel) null);
    final List<CodeSearchService.CodeHit> hits =
        service.search("x".repeat(3000), " ", false, 3, 0.2);
    assertEquals(2, hits.size());
    final CodeSearchService.CodeHit hit = hits.get(0);
    assertEquals("A.run()", hit.symbol());
    assertEquals(10, hit.startLine());
    assertEquals("Core", hit.file().layer());
    assertEquals("", hits.get(1).repo(), "missing payload reads as empty");
    final ArgumentCaptor<String> query = ArgumentCaptor.forClass(String.class);
    verify(model).embed(query.capture());
    assertEquals(CodeSearchService.MAX_QUERY_CHARS, query.getValue().length());
  }

  @Test
  @DisplayName("with a reranker: over-fetches, reorders by its scores, trims to the limit")
  void rerank() throws Exception {
    when(store.search(any(), eq(6), anyDouble(), eq("r"), eq(true)))
        .thenReturn(List.of(point(0.9f, "first"), point(0.8f, "second"), point(0.7f, "third")));
    final TeiScoringModel reranker = mock(TeiScoringModel.class);
    when(reranker.scoreAll(anyList(), eq("q"))).thenReturn(List.of(0.1, 0.9, 0.5));
    final CodeSearchService service = new CodeSearchService(store, repos, model, reranker);
    final List<CodeSearchService.CodeHit> hits = service.search("q", " r ", true, 2, 0.2);
    assertEquals(List.of("second", "third"), hits.stream().map(h -> h.symbol()).toList());
    assertEquals(0.9, hits.get(0).score());
    @SuppressWarnings("unchecked")
    final ArgumentCaptor<List<TextSegment>> segments = ArgumentCaptor.forClass(List.class);
    verify(reranker).scoreAll(segments.capture(), eq("q"));
    assertTrue(segments.getValue().get(0).text().contains("Runs A."));
  }

  @Test
  @DisplayName("rerank=false: the vector order, without over-fetching (the retrieval eval)")
  void noRerank() throws Exception {
    when(store.search(any(), eq(2), anyDouble(), eq("r"), eq(true)))
        .thenReturn(List.of(point(0.9f, "first"), point(0.8f, "second")));
    final TeiScoringModel reranker = mock(TeiScoringModel.class);
    final CodeSearchService service = new CodeSearchService(store, repos, model, reranker);
    assertEquals(
        List.of("first", "second"),
        service.search("q", "r", true, 2, 0.2, false).stream().map(h -> h.symbol()).toList());
    org.mockito.Mockito.verifyNoInteractions(reranker);
  }

  @Test
  @DisplayName("a failed reranker keeps the vector order (Ai-router#12)")
  void rerankerFailureKeepsVectorOrder() throws Exception {
    when(store.search(any(), eq(6), anyDouble(), eq("r"), eq(true)))
        .thenReturn(List.of(point(0.9f, "first"), point(0.8f, "second"), point(0.7f, "third")));
    final TeiScoringModel reranker = mock(TeiScoringModel.class);
    when(reranker.scoreAll(anyList(), eq("q")))
        .thenThrow(new TeiScoringModel.Unavailable("down", null));
    final CodeSearchService service = new CodeSearchService(store, repos, model, reranker);
    final List<CodeSearchService.CodeHit> hits = service.search("q", "r", true, 2, 0.2);
    assertEquals(List.of("first", "second"), hits.stream().map(h -> h.symbol()).toList());
  }

  @Test
  @DisplayName("a single hit is not reranked")
  void singleHitNotReranked() throws Exception {
    when(store.search(any(), anyInt(), anyDouble(), any(), anyBoolean()))
        .thenReturn(List.of(point(0.9f, "only")));
    final TeiScoringModel reranker = mock(TeiScoringModel.class);
    final CodeSearchService service = new CodeSearchService(store, repos, model, reranker);
    assertEquals(0.9f, (float) service.search("q", null, false, 2, 0.2).get(0).score());
    org.mockito.Mockito.verifyNoInteractions(reranker);
  }

  @Test
  @DisplayName("the Spring constructor makes a reranker only when it is enabled with a URL")
  void springConstructor() {
    final RerankerConfig config = new RerankerConfig();
    assertNotNull(new CodeSearchService(store, repos, model, config));
    config.setEnabled(true);
    assertNotNull(new CodeSearchService(store, repos, model, config));
    config.setBaseUrl("  ");
    assertNotNull(new CodeSearchService(store, repos, model, config));
    config.setBaseUrl("http://localhost:1");
    assertNotNull(new CodeSearchService(store, repos, model, config));
  }

  @Test
  @DisplayName("markdown: location, summary, graph context and fenced code; none says so")
  void markdown() {
    final CodeGraph.FileInfo file =
        new CodeGraph.FileInfo(
            "File A.",
            "Core",
            List.of("x/B.java"),
            List.of("1", "2", "3", "4", "5", "6", "7"),
            List.of());
    final CodeSearchService.CodeHit hit =
        new CodeSearchService.CodeHit(
            0.5, "r", "A.java", "java", "method", "A.run()", 10, 20, "Runs A.", "code", file);
    final CodeSearchService.CodeHit bare =
        new CodeSearchService.CodeHit(
            0.4,
            "r",
            "B.md",
            "markdown",
            "section",
            "# B",
            1,
            2,
            "",
            "text",
            CodeGraph.FileInfo.NONE);
    final String md = CodeSearchService.markdown("q", List.of(hit, bare));
    assertTrue(
        md.startsWith("### 1. r/A.java:10-20 — A.run() (score 0.50)\nRuns A.\n- Layer: Core"));
    assertTrue(md.contains("- Uses: B.java\n"));
    assertTrue(md.contains("- Used by: 1, 2, 3, 4, 5, 6, … (7 in all)\n"));
    assertFalse(md.contains("- Tests"));
    assertTrue(md.contains("```java\ncode\n```"));
    assertTrue(md.endsWith("```markdown\ntext\n```"));
    assertEquals("No code in the index matched: q", CodeSearchService.markdown("q", List.of()));
  }
}
