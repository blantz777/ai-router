package com.lantz.airouter.code;

import static io.qdrant.client.ValueFactory.value;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.qdrant.client.PointIdFactory;
import io.qdrant.client.grpc.Points.RetrievedPoint;
import java.nio.charset.StandardCharsets;
import java.util.List;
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

  @Test
  @DisplayName("an empty collection builds an empty index")
  void emptyCollection() throws Exception {
    when(store.chunks()).thenReturn(List.of());
    index.rebuild();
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
