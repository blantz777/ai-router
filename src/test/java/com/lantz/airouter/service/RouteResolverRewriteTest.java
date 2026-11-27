package com.lantz.airouter.service;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lantz.airouter.classifier.FollowUp;
import com.lantz.airouter.memory.SessionMemoryStore;
import com.lantz.protocol.backend.ChatTurn;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("RouteResolver with the search rewrite")
class RouteResolverRewriteTest {

  private static final String REWRITE = "JDK 27 new features";
  private final RoutingFixture f = new RoutingFixture();
  private final AtomicInteger calls = new AtomicInteger();

  @BeforeEach
  void setUp() {
    f.store(new SessionMemoryStore(30)).probe().provider("local").build();
    f.memory.useClientHistory(
        "s",
        List.of(
            new ChatTurn("user", "What is new in JDK 28?"), new ChatTurn("assistant", "Lots.")));
    f.resolver.setSearchRewriter(
        new SearchRewriter(
            (system, user) -> {
              calls.incrementAndGet();
              return REWRITE;
            },
            5_000));
  }

  @Test
  @DisplayName("the probe gets a second look with the rewrite, and the agents search it too")
  void probesRewrite() {
    when(f.ragProbe.hasRelevantDocuments(REWRITE)).thenReturn(true);
    final RouteDecision d =
        f.resolver.classified(f.resolver.resolve("And what about 27?", "auto", "s"));
    assertAll(
        () -> assertEquals("rag", d.category()),
        () -> assertEquals(REWRITE, d.searchParams().get(FollowUp.SEARCH_REWRITE)),
        () -> assertEquals(1, calls.get()));
  }

  @Test
  @DisplayName("a request that never searches never calls the model")
  void lazy() {
    f.resolver.resolve("And what about 27?", "auto", "s");
    assertEquals(0, calls.get());
  }

  @Test
  @DisplayName("no rewrite for a route that doesn't search, a tool match or a sessionless request")
  void notEligible() {
    assertAll(
        () -> assertSame(SearchRewrite.NONE, f.resolver.resolve("and 27?", "coder", "s").rewrite()),
        () -> assertSame(SearchRewrite.NONE, f.resolver.resolve("and 27?", "auto", null).rewrite()),
        () ->
            assertSame(
                SearchRewrite.NONE, f.resolver.resolve("and 27?", "auto", "s:scorer").rewrite()));
  }

  @Test
  @DisplayName("the rules' own match is enough: the rewrite isn't probed")
  void rulesFirst() {
    when(f.ragProbe.hasRelevantDocuments(org.mockito.ArgumentMatchers.anyString()))
        .thenReturn(true);
    final RouteDecision d =
        f.resolver.classified(f.resolver.resolve("And what about 27?", "auto", "s"));
    assertEquals("rag", d.category());
    verify(f.ragProbe, never()).hasRelevantDocuments(REWRITE);
  }

  @Test
  @DisplayName("a rewrite equal to the search text, or after an empty search, isn't a second lane")
  void notSecondLane() {
    final RouteDecision d = f.resolver.resolve("And what about 27?", "auto", "s");
    final SearchRewrite same =
        new SearchRewrite(
            () -> java.util.concurrent.CompletableFuture.completedFuture(d.searchText()),
            1_000,
            System::currentTimeMillis);
    assertAll(
        () -> assertNull(d.withRewrite(same).searchRewrite()),
        () -> assertNull(d.afterEmptySearch().searchParams().get(FollowUp.SEARCH_REWRITE)),
        () ->
            assertSame(
                SearchRewrite.NONE,
                new RouteDecision(
                        "p", null, null, null, "p", "p", null, null, null, false, null, null, false,
                        false, null)
                    .rewrite()));
  }
}
