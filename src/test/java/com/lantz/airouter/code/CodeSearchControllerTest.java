package com.lantz.airouter.code;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("CodeSearchController")
class CodeSearchControllerTest {

  private final CodeSearchService search = mock(CodeSearchService.class);
  private final CodeIndexer indexer = mock(CodeIndexer.class);
  private final CodeSearchController controller =
      new CodeSearchController(search, indexer, new CodeSearchProperties());

  @Test
  @DisplayName("search uses the default limit, clamps a given one, and passes the filters")
  void search() throws Exception {
    final List<CodeSearchService.CodeHit> hits = List.of(CodeContextRetrieverTest.hit(""));
    when(search.search("q", null, false, 8, 0.2)).thenReturn(hits);
    when(search.search("q", "r", true, 50, 0.2)).thenReturn(hits);
    when(search.search("q", "r", true, 1, 0.2)).thenReturn(List.of());
    assertSame(hits, controller.search("q", null, false, null));
    assertSame(hits, controller.search("q", "r", true, 500));
    assertEquals(List.of(), controller.search("q", "r", true, 0));
  }

  @Test
  @DisplayName("status is the indexer's; index queues a run and answers 202")
  void statusAndIndex() {
    final CodeIndexer.Status status =
        new CodeIndexer.Status("code_v1", false, null, 0, null, Map.of());
    when(indexer.status()).thenReturn(status);
    assertSame(status, controller.status());
    final var response = controller.index();
    assertEquals(202, response.getStatusCode().value());
    assertEquals(Map.of("queued", true), response.getBody());
    verify(indexer).requestRun();
  }
}
