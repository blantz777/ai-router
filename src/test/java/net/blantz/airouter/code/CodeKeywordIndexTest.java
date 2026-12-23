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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.qdrant.client.PointIdFactory;
import io.qdrant.client.grpc.Points.RetrievedPoint;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("CodeKeywordIndex")
class CodeKeywordIndexTest {

  private final CodeIndexStore store = mock(CodeIndexStore.class);
  private final CodeKeywordIndex index = new CodeKeywordIndex(store);

  static RetrievedPoint chunk(
      final String id,
      final String repo,
      final String symbol,
      final String code,
      final boolean test) {
    final RetrievedPoint.Builder p =
        RetrievedPoint.newBuilder()
            .setId(PointIdFactory.id(UUID.nameUUIDFromBytes(id.getBytes(StandardCharsets.UTF_8))))
            .putPayload("repo", value(repo))
            .putPayload("path", value("src/" + symbol + ".java"))
            .putPayload("symbol", value(symbol))
            .putPayload("text_segment", value(code));
    if (test) p.putPayload("test", value(true));
    return p.build();
  }

  static String uuid(final String id) {
    return UUID.nameUUIDFromBytes(id.getBytes(StandardCharsets.UTF_8)).toString();
  }

  @Test
  @DisplayName("words: identifiers lower-cased, plus their camel-case and underscore parts")
  void words() {
    assertEquals(
        List.of("codeindexstore", "code", "index", "store", "max_results", "max", "results", "url"),
        CodeKeywordIndex.words("CodeIndexStore a max_results URL"));
    assertEquals(List.of("httpclient", "http", "client"), CodeKeywordIndex.words("HTTPClient"));
    assertEquals(List.of(), CodeKeywordIndex.words("a 9 — ."));
  }

  @Test
  @DisplayName("before the first build: nothing loaded, nothing found")
  void empty() {
    assertFalse(index.loaded());
    assertEquals(0, index.size());
    assertTrue(index.search("anything", 5, null, true).isEmpty());
  }

  @Test
  @DisplayName("BM25: the chunk naming the question's words first; filters by repo and tests")
  void search() throws Exception {
    when(store.chunks())
        .thenReturn(
            List.of(
                chunk("a", "r1", "NodeGate", "class NodeGate { Queue waiting; }", false),
                chunk("b", "r1", "Router", "void route() { gate.acquire(); }", false),
                chunk("c", "r2", "NodeGateTest", "void queues() { NodeGate gate; }", true),
                chunk("d", "r2", "Other", "int x;", false)));
    index.rebuild();
    assertTrue(index.loaded());
    assertEquals(4, index.size());
    final List<CodeKeywordIndex.Match> all =
        index.search("Where is the node gate queue?", 10, null, true);
    assertEquals(uuid("a"), all.get(0).id());
    assertEquals(3, all.size(), "a chunk sharing no word isn't a match");
    assertTrue(all.get(0).score() > all.get(1).score());
    assertEquals("NodeGate", all.get(0).payload().get("symbol").getStringValue());
    assertEquals(
        List.of(uuid("a"), uuid("b")),
        index.search("node gate", 10, "r1", false).stream().map(m -> m.id()).toList());
    assertEquals(
        List.of(uuid("a"), uuid("b")),
        index.search("node gate", 10, null, false).stream().map(m -> m.id()).toList(),
        "the test chunk is left out");
    assertEquals(1, index.search("node gate", 1, null, true).size());
    assertTrue(index.search("unknownword", 5, null, true).isEmpty());
    assertTrue(index.search("node", 0, null, true).isEmpty());
  }

  /** BM25 (k1 1.2, b 0.75) of one document, worked out from the formula, not by the index. */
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
  @DisplayName("scores are BM25 with k1 1.2, b 0.75 and the corpus's average length, best first")
  void scoresAreBm25() throws Exception {
    final List<RetrievedPoint> corpus =
        List.of(
            chunk(
                "a",
                "r1",
                "Other",
                "int unrelated; long words here and there and more gate",
                false),
            chunk("b", "r1", "NodeGate", "class NodeGate { gate gate queue waiting; }", false),
            chunk("c", "r1", "Gate", "gate", false),
            chunk("d", "r1", "Queue", "queue of things that wait for a gate to open", false));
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
    assertFalse(uuid("a").equals(matches.get(0).id()), "not in the collection's order");
  }

  @Test
  @DisplayName("a test flag set to false is not a test; a repo filter leaves other repos out")
  void onlyTheAskedRepoAndOnlyFlaggedTestsAreLeftOut() throws Exception {
    final RetrievedPoint notTest =
        RetrievedPoint.newBuilder(chunk("n", "r1", "Gate", "gate", false))
            .putPayload("test", value(false))
            .build();
    when(store.chunks())
        .thenReturn(
            List.of(
                notTest,
                chunk("o", "r2", "Gate", "gate", false),
                chunk("t", "r1", "GateTest", "gate", true)));
    index.rebuild();
    assertEquals(
        List.of(uuid("n")),
        index.search("gate", 10, "r1", false).stream().map(CodeKeywordIndex.Match::id).toList());
    assertTrue(index.search("gate", -1, null, true).isEmpty(), "a negative limit finds nothing");
  }

  @Test
  @DisplayName("an empty collection builds an empty index, and says how long that took")
  void emptyCollection() throws Exception {
    when(store.chunks()).thenReturn(List.of());
    try (CodeLogCapture logs = new CodeLogCapture(CodeKeywordIndex.class)) {
      index.rebuild();
      final Object millis = logs.events("Code search: keyword index").get(0).getArgumentArray()[1];
      final long ms = ((Number) millis).longValue();
      assertTrue(ms >= 0 && ms < 60_000, "milliseconds: " + ms);
    }
    assertTrue(index.loaded());
    assertTrue(index.search("node", 3, null, true).isEmpty());
  }

  @Test
  @DisplayName("text: repo/path — symbol, then the code; missing keys read as empty")
  void text() {
    assertEquals(
        "r1/src/A.java — A\ncode",
        CodeKeywordIndex.text(chunk("x", "r1", "A", "code", false).getPayloadMap()));
    assertEquals("/ — \n", CodeKeywordIndex.text(java.util.Map.of()));
  }
}
