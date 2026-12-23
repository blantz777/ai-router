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

import static io.qdrant.client.ValueFactory.value;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import io.qdrant.client.PointIdFactory;
import io.qdrant.client.grpc.JsonWithInt.Value;
import io.qdrant.client.grpc.Points.ScoredPoint;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import net.blantz.airouter.config.RerankerConfig;
import net.blantz.airouter.rag.TeiScoringModel;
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
    return point(score, symbol, "id-" + symbol);
  }

  static ScoredPoint point(final float score, final String symbol, final String id) {
    return ScoredPoint.newBuilder()
        .setId(
            PointIdFactory.id(
                java.util.UUID.nameUUIDFromBytes(id.getBytes(StandardCharsets.UTF_8))))
        .setScore(score)
        .putAllPayload(payload(symbol))
        .build();
  }

  static Map<String, Value> payload(final String symbol) {
    return Map.of(
        "repo", value("r"),
        "path", value("A.java"),
        "language", value("java"),
        "kind", value("method"),
        "symbol", value(symbol),
        "start_line", value(10),
        "end_line", value(20),
        "summary", value("Runs A."),
        "text_segment", value("void run() {}"));
  }

  private static List<String> symbols(final List<CodeSearchService.CodeHit> hits) {
    return hits.stream().map(CodeSearchService.CodeHit::symbol).toList();
  }

  static String uuid(final String id) {
    return java.util.UUID.nameUUIDFromBytes(id.getBytes(StandardCharsets.UTF_8)).toString();
  }

  private CodeSearchService service(final TeiScoringModel reranker, final int candidates) {
    return new CodeSearchService(store, repos, CodeEmbedder.of(model), reranker, candidates, -1);
  }

  @BeforeEach
  void setUp() throws Exception {
    final Path repo = root.resolve("r");
    Files.createDirectories(repo.resolve(".git"));
    Files.createDirectories(repo.resolve(".ua"));
    Files.writeString(repo.resolve(".ua/knowledge-graph.json"), CodeGraphTest.GRAPH);
    final CodeSearchProperties props = new CodeSearchProperties();
    props.setRoots(List.of(root.toString()));
    props.setGraph("ua");
    repos = new CodeRepos(props);
    when(model.embed(anyString())).thenReturn(Response.from(Embedding.from(new float[] {1f})));
  }

  @Test
  @DisplayName("embeds the query (cut to the maximum), searches, and decodes payload + graph info")
  void search() throws Exception {
    when(store.search(any(), eq(3), eq(0.2), isNull(), eq(false)))
        .thenReturn(
            List.of(
                point(0.7f, "A.run()"),
                ScoredPoint.newBuilder().setId(PointIdFactory.id(7)).setScore(0.1f).build()));
    final List<CodeSearchService.CodeHit> hits =
        service(null, 1).search("x".repeat(3000), " ", false, 3, 0.2);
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

  static ScoredPoint doc(final float score, final String symbol) {
    final Map<String, Value> payload = new java.util.HashMap<>(payload(symbol));
    payload.put("language", value(CodeSearchService.DOC_LANGUAGE));
    return ScoredPoint.newBuilder()
        .setId(
            PointIdFactory.id(
                java.util.UUID.nameUUIDFromBytes(symbol.getBytes(StandardCharsets.UTF_8))))
        .setScore(score)
        .putAllPayload(payload)
        .build();
  }

  @Test
  @DisplayName("Markdown hits past max-doc-hits move behind the code, in order")
  void docCap() throws Exception {
    when(store.search(any(), anyInt(), anyDouble(), isNull(), eq(false)))
        .thenReturn(
            List.of(
                doc(0.9f, "d1"),
                doc(0.8f, "d2"),
                doc(0.7f, "d3"),
                point(0.6f, "c1"),
                doc(0.5f, "d4"),
                point(0.4f, "c2")));
    final CodeSearchService capped =
        new CodeSearchService(store, repos, CodeEmbedder.of(model), null, 6, 1);
    assertEquals(
        List.of("d1", "c1", "c2", "d2", "d3", "d4"),
        capped.search("q", null, false, 6, 0.2).stream().map(h -> h.symbol()).toList());
    final TeiScoringModel reranker = mock(TeiScoringModel.class);
    when(reranker.scoreAll(anyList(), eq("q"))).thenReturn(List.of(0.9, 0.8, 0.7, 0.6, 0.5, 0.4));
    final CodeSearchService reranked =
        new CodeSearchService(store, repos, CodeEmbedder.of(model), reranker, 6, 0);
    assertEquals(
        List.of("c1", "c2", "d1", "d2", "d3", "d4"),
        reranked.search("q", null, false, 6, 0.2).stream().map(h -> h.symbol()).toList());
    assertEquals(
        List.of("c1", "c2", "d1"),
        reranked.contextSearch("q", null, 3, 0.2, 0.45, 0.2).stream()
            .map(h -> h.symbol())
            .toList());
    final CodeSearchService uncapped =
        new CodeSearchService(store, repos, CodeEmbedder.of(model), null, 6, -1);
    assertEquals(
        List.of("d1", "d2", "d3", "c1", "d4", "c2"),
        symbols(uncapped.search("q", null, false, 6, 0.2)),
        "a negative max-doc-hits is no cap: Markdown stays where it ranked");
  }

  @Test
  @DisplayName("the reranker reads only the first rerank-candidates of the fused list")
  void onlyTheCandidatesAreReranked() throws Exception {
    when(store.search(any(), anyInt(), anyDouble(), any(), anyBoolean()))
        .thenReturn(List.of(point(0.9f, "a"), point(0.8f, "b")));
    final CodeKeywordIndex keywords = mock(CodeKeywordIndex.class);
    when(keywords.search("q", 2, null, false))
        .thenReturn(
            List.of(
                new CodeKeywordIndex.Match("k1", 3, payload("c")),
                new CodeKeywordIndex.Match("k2", 2, payload("d"))));
    final TeiScoringModel reranker = mock(TeiScoringModel.class);
    when(reranker.scoreAll(anyList(), eq("q"))).thenReturn(List.of(0.1, 0.9));
    final CodeSearchService service = service(reranker, 2);
    service.setKeywordIndex(keywords);
    assertEquals(2, service.search("q", null, false, 2, 0).size());
    // Four fused hits, two candidates: what the reranker is sent is the behaviour here.
    @SuppressWarnings("unchecked")
    final ArgumentCaptor<List<TextSegment>> segments = ArgumentCaptor.forClass(List.class);
    verify(reranker).scoreAll(segments.capture(), eq("q"));
    assertEquals(2, segments.getValue().size());
  }

  @Test
  @DisplayName("with no reranker, or one that is down, the hits past the candidates are dropped")
  void hitsPastTheCandidatesAreDroppedWithoutARerank() throws Exception {
    when(store.search(any(), eq(2), anyDouble(), isNull(), eq(false)))
        .thenReturn(List.of(doc(0.9f, "d1"), doc(0.8f, "d2")));
    final CodeKeywordIndex keywords = mock(CodeKeywordIndex.class);
    when(keywords.search("q", 2, null, false))
        .thenReturn(
            List.of(
                new CodeKeywordIndex.Match("k1", 3, payload("c1")),
                new CodeKeywordIndex.Match("k2", 2, payload("c2"))));
    final TeiScoringModel down = mock(TeiScoringModel.class);
    when(down.scoreAll(anyList(), eq("q")))
        .thenThrow(new TeiScoringModel.Unavailable("down", null));
    for (final TeiScoringModel reranker : java.util.Arrays.asList(null, down)) {
      // Fused: d1, c1, d2, c2. Only the first two count; the doc cap then moves d1 behind c1.
      final CodeSearchService service =
          new CodeSearchService(store, repos, CodeEmbedder.of(model), reranker, 2, 0);
      service.setKeywordIndex(keywords);
      assertEquals(
          List.of("c1", "d1"),
          symbols(service.contextSearch("q", null, 2, 0, 0, 0)),
          reranker == null ? "no reranker" : "reranker down");
    }
  }

  @Test
  @DisplayName("points with numeric ids stay distinct")
  void pointsWithNumericIdsStayDistinct() throws Exception {
    when(store.search(any(), anyInt(), anyDouble(), any(), anyBoolean()))
        .thenReturn(
            List.of(
                ScoredPoint.newBuilder()
                    .setId(PointIdFactory.id(7))
                    .setScore(0.9f)
                    .putAllPayload(payload("seven"))
                    .build(),
                ScoredPoint.newBuilder()
                    .setId(PointIdFactory.id(8))
                    .setScore(0.8f)
                    .putAllPayload(payload("eight"))
                    .build()));
    assertEquals(
        List.of("seven", "eight"), symbols(service(null, 2).search("q", null, false, 2, 0)));
  }

  @Test
  @DisplayName(
      "with a reranker: fetches the candidates, reorders by its scores, trims to the limit")
  void rerank() throws Exception {
    when(store.search(any(), eq(6), anyDouble(), eq("r"), eq(true)))
        .thenReturn(List.of(point(0.9f, "first"), point(0.8f, "second"), point(0.7f, "third")));
    final TeiScoringModel reranker = mock(TeiScoringModel.class);
    when(reranker.scoreAll(anyList(), eq("q"))).thenReturn(List.of(0.1, 0.9, 0.5));
    final List<CodeSearchService.CodeHit> hits =
        service(reranker, 6).search("q", " r ", true, 2, 0.2);
    assertEquals(List.of("second", "third"), hits.stream().map(h -> h.symbol()).toList());
    assertEquals(0.9, hits.get(0).score());
    @SuppressWarnings("unchecked")
    final ArgumentCaptor<List<TextSegment>> segments = ArgumentCaptor.forClass(List.class);
    verify(reranker).scoreAll(segments.capture(), eq("q"));
    assertTrue(segments.getValue().get(0).text().contains("Runs A."));
  }

  @Test
  @DisplayName("a limit above the candidates fetches the limit")
  void limitAboveCandidates() throws Exception {
    when(store.search(any(), eq(5), anyDouble(), any(), anyBoolean()))
        .thenReturn(List.of(point(0.9f, "first")));
    assertEquals(1, service(null, 2).search("q", null, false, 5, 0.2).size());
  }

  @Test
  @DisplayName("rerank=false: the fused order, no reranker call (the retrieval eval)")
  void noRerank() throws Exception {
    when(store.search(any(), eq(2), anyDouble(), eq("r"), eq(true)))
        .thenReturn(List.of(point(0.9f, "first"), point(0.8f, "second")));
    final TeiScoringModel reranker = mock(TeiScoringModel.class);
    assertEquals(
        List.of("first", "second"),
        service(reranker, 2).search("q", "r", true, 2, 0.2, false).stream()
            .map(h -> h.symbol())
            .toList());
    org.mockito.Mockito.verifyNoInteractions(reranker);
  }

  @Test
  @DisplayName("a failed reranker keeps the fused order (Ai-router#12)")
  void rerankerFailureKeepsFusedOrder() throws Exception {
    when(store.search(any(), eq(6), anyDouble(), eq("r"), eq(true)))
        .thenReturn(List.of(point(0.9f, "first"), point(0.8f, "second"), point(0.7f, "third")));
    final TeiScoringModel reranker = mock(TeiScoringModel.class);
    when(reranker.scoreAll(anyList(), eq("q")))
        .thenThrow(new TeiScoringModel.Unavailable("down", null));
    final List<CodeSearchService.CodeHit> hits =
        service(reranker, 6).search("q", "r", true, 2, 0.2);
    assertEquals(List.of("first", "second"), hits.stream().map(h -> h.symbol()).toList());
  }

  @Test
  @DisplayName("nothing found: the reranker isn't called")
  void nothingFound() throws Exception {
    when(store.search(any(), anyInt(), anyDouble(), any(), anyBoolean())).thenReturn(List.of());
    final TeiScoringModel reranker = mock(TeiScoringModel.class);
    assertTrue(service(reranker, 3).search("q", null, false, 2, 0.2).isEmpty());
    org.mockito.Mockito.verifyNoInteractions(reranker);
  }

  @Test
  @DisplayName("the keyword lane: fused by reciprocal rank; a keyword-only hit has score 0")
  void keywordFusion() throws Exception {
    when(store.search(any(), eq(3), anyDouble(), isNull(), eq(false)))
        .thenReturn(List.of(point(0.9f, "a"), point(0.8f, "b")));
    final CodeKeywordIndex keywords = mock(CodeKeywordIndex.class);
    when(keywords.search("q", 3, null, false))
        .thenReturn(
            List.of(
                new CodeKeywordIndex.Match(uuid("id-b"), 5, payload("b")),
                new CodeKeywordIndex.Match(uuid("id-c"), 4, payload("c"))));
    final CodeSearchService service = service(null, 3);
    service.setKeywordIndex(keywords);
    final List<CodeSearchService.CodeHit> hits = service.search("q", null, false, 3, 0.2);
    assertEquals(List.of("b", "a", "c"), hits.stream().map(h -> h.symbol()).toList());
    assertEquals(0.8f, (float) hits.get(0).score(), "a vector hit keeps its vector score");
    assertEquals(0.0, hits.get(2).score());
  }

  @Test
  @DisplayName("the question can't be embedded: the keyword lane alone")
  void embedFailureKeywordOnly() throws Exception {
    final CodeEmbedder broken = mock(CodeEmbedder.class);
    when(broken.embedQuery(anyString())).thenThrow(new IllegalStateException("down"));
    final CodeKeywordIndex keywords = mock(CodeKeywordIndex.class);
    when(keywords.search(anyString(), anyInt(), any(), anyBoolean()))
        .thenReturn(List.of(new CodeKeywordIndex.Match("k", 1, payload("kw"))));
    final CodeSearchService service = new CodeSearchService(store, repos, broken, null, 3, -1);
    service.setKeywordIndex(keywords);
    assertEquals(
        List.of("kw"),
        service.search("q", null, false, 3, 0.2).stream().map(h -> h.symbol()).toList());
    org.mockito.Mockito.verifyNoInteractions(store);
  }

  @Test
  @DisplayName(
      "context: the reranker's bar when it scored, else the vector bar; a bar is inclusive")
  void contextSearch() throws Exception {
    when(store.search(any(), anyInt(), anyDouble(), any(), eq(false)))
        .thenReturn(List.of(point(0.9f, "a"), point(0.3f, "b"), point(0.6f, "c")));
    final TeiScoringModel reranker = mock(TeiScoringModel.class);
    when(reranker.scoreAll(anyList(), eq("q"))).thenReturn(List.of(0.2, 0.8, 0.5));
    assertEquals(
        List.of("b", "c"),
        symbols(service(reranker, 3).contextSearch("q", null, 4, 0.2, 0.5, 0.5)),
        "c scores exactly the bar, which clears it");
    // Exactly the reranker's bar and under the vector bar: the reranker's bar alone decides.
    when(reranker.scoreAll(anyList(), eq("q"))).thenReturn(List.of(0.5, 0.4, 0.4));
    assertEquals(
        List.of("a"), symbols(service(reranker, 3).contextSearch("q", null, 4, 0, 0.9, 0.5)));
    // No reranker at all: the vector bar, whatever the reranker's bar is.
    assertEquals(
        List.of("a", "c"), symbols(service(null, 3).contextSearch("q", null, 4, 0, 0.5, 0.0)));
    when(reranker.scoreAll(anyList(), eq("q")))
        .thenThrow(new TeiScoringModel.Unavailable("down", null));
    assertEquals(
        List.of("a", "c"),
        service(reranker, 3).contextSearch("q", null, 4, 0.2, 0.5, 0.5).stream()
            .map(h -> h.symbol())
            .toList());
    assertEquals(
        List.of("a"),
        service(reranker, 3).contextSearch("q", null, 1, 0.2, 0.5, 0.5).stream()
            .map(h -> h.symbol())
            .toList());
  }

  @Test
  @DisplayName("the Spring constructor makes a reranker only when it is enabled with a URL")
  void springConstructor() {
    final RerankerConfig config = new RerankerConfig();
    final CodeSearchProperties props = new CodeSearchProperties();
    final CodeEmbedder embedder = CodeEmbedder.of(model);
    assertNotNull(new CodeSearchService(store, repos, embedder, config, props));
    assertNull(CodeSearchService.reranker(config));
    config.setEnabled(true);
    assertNull(CodeSearchService.reranker(config));
    config.setBaseUrl(null);
    assertNull(CodeSearchService.reranker(config), "enabled, but nowhere to call");
    config.setBaseUrl("  ");
    assertNull(CodeSearchService.reranker(config));
    config.setBaseUrl("http://localhost:1");
    assertNotNull(CodeSearchService.reranker(config));
    config.setEnabled(false);
    assertNull(CodeSearchService.reranker(config));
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

  @Test
  @DisplayName("markdown: numbered headings, no empty summary or layer, tests listed, 6 in full")
  void markdownLeavesOutWhatAHitLacks() {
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
