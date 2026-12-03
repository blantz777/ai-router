package com.lantz.airouter.code;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.rag.query.Metadata;
import dev.langchain4j.rag.query.Query;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("CodeContextRetriever (edge cases)")
class CodeContextRetrieverMutationTest {

  private final CodeSearchService search = mock(CodeSearchService.class);
  private final CodeContextRetriever retriever =
      new CodeContextRetriever(search, new CodeSearchProperties());

  private static Query withSession(final String session) {
    return Query.from("q", Metadata.from(UserMessage.from("q"), session, List.of()));
  }

  @Test
  @DisplayName("without a project scope, a query with metadata searches every repo")
  void noScope() throws Exception {
    when(search.contextSearch(eq("q"), isNull(), eq(4), eq(0.2), eq(0.45), eq(0.2)))
        .thenReturn(List.of(CodeContextRetrieverTest.hit("")));
    assertEquals(1, retriever.retrieve(withSession("sess")).size());
  }

  @Test
  @DisplayName("with a project scope, a query without metadata searches every repo")
  void scopeWithoutMetadata() throws Exception {
    final ProjectScope scope = new ProjectScope();
    scope.set("sess", "Ai-router");
    retriever.setProjectScope(scope);
    when(search.contextSearch(eq("q"), isNull(), eq(4), eq(0.2), eq(0.45), eq(0.2)))
        .thenReturn(List.of(CodeContextRetrieverTest.hit("")));
    assertEquals(1, retriever.retrieve(Query.from("q")).size());
  }
}
