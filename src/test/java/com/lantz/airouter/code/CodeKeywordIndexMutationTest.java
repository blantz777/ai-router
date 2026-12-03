package com.lantz.airouter.code;

import static io.qdrant.client.ValueFactory.value;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.qdrant.client.grpc.Points.RetrievedPoint;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("CodeKeywordIndex (exact scores)")
class CodeKeywordIndexMutationTest {

  private final CodeIndexStore store = mock(CodeIndexStore.class);
  private final CodeKeywordIndex index = new CodeKeywordIndex(store);

  /** BM25 of one document, computed independently of the index. */
  private static double bm25(
      final List<RetrievedPoint> corpus, final RetrievedPoint doc, final List<String> terms) {
    final int n = corpus.size();
    double total = 0;
    final Map<String, Integer> df = new HashMap<>();
    for (final RetrievedPoint p : corpus) {
      final List<String> words = CodeKeywordIndex.words(CodeKeywordIndex.text(p.getPayloadMap()));
      total += words.size();
      for (final String w : new HashSet<>(words)) df.merge(w, 1, Integer::sum);
    }
    final double average = Math.max(1.0, total / n);
    final List<String> words = CodeKeywordIndex.words(CodeKeywordIndex.text(doc.getPayloadMap()));
    double score = 0;
    for (final String term : Set.copyOf(terms)) {
      final long tf = words.stream().filter(term::equals).count();
      if (tf == 0) continue;
      final int c = df.get(term);
      final double idf = Math.log(1 + (n - c + 0.5) / (c + 0.5));
      score += idf * tf * 2.2 / (tf + 1.2 * (0.25 + 0.75 * words.size() / average));
    }
    return score;
  }

  @Test
  @DisplayName("scores are BM25 with k1 1.2, b 0.75 and the corpus's average length")
  void exactScores() throws Exception {
    final List<RetrievedPoint> corpus =
        List.of(
            CodeKeywordIndexTest.chunk(
                "a",
                "r1",
                "Other",
                "int unrelated; long words here and there and more gate",
                false),
            CodeKeywordIndexTest.chunk(
                "b", "r1", "NodeGate", "class NodeGate { gate gate queue waiting; }", false),
            CodeKeywordIndexTest.chunk("c", "r1", "Gate", "gate", false),
            CodeKeywordIndexTest.chunk(
                "d", "r1", "Queue", "queue of things that wait for a gate to open", false));
    when(store.chunks()).thenReturn(corpus);
    index.rebuild();
    final List<String> terms = List.of("gate", "queue");
    final List<CodeKeywordIndex.Match> matches = index.search("gate queue", 10, null, true);
    assertEquals(4, matches.size());
    for (final CodeKeywordIndex.Match m : matches) {
      final RetrievedPoint doc =
          corpus.stream().filter(p -> p.getId().getUuid().equals(m.id())).findFirst().orElseThrow();
      assertEquals(bm25(corpus, doc, terms), m.score(), 1e-9, m.id());
    }
    for (int i = 1; i < matches.size(); i++) {
      assertTrue(matches.get(i - 1).score() >= matches.get(i).score(), "best first");
    }
    assertTrue(!CodeKeywordIndexTest.uuid("a").equals(matches.get(0).id()), "sorted");
  }

  @Test
  @DisplayName("a test flag set to false is not a test; a repo filter leaves other repos out")
  void filters() throws Exception {
    final RetrievedPoint notTest =
        RetrievedPoint.newBuilder(CodeKeywordIndexTest.chunk("n", "r1", "Gate", "gate", false))
            .putPayload("test", value(false))
            .build();
    when(store.chunks())
        .thenReturn(
            List.of(
                notTest,
                CodeKeywordIndexTest.chunk("o", "r2", "Gate", "gate", false),
                CodeKeywordIndexTest.chunk("t", "r1", "GateTest", "gate", true)));
    index.rebuild();
    assertEquals(
        List.of(CodeKeywordIndexTest.uuid("n")),
        index.search("gate", 10, "r1", false).stream().map(CodeKeywordIndex.Match::id).toList());
    assertTrue(index.search("gate", -1, null, true).isEmpty());
  }
}
