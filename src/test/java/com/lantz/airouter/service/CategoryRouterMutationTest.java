package com.lantz.airouter.service;

import static com.lantz.airouter.service.RoutingFixture.plain;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lantz.airouter.classifier.PromptClassifier;
import com.lantz.airouter.config.LocalConfig;
import com.lantz.airouter.feedback.RequestTrace;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** {@link CategoryRouter} over mocked handlers. */
@DisplayName("CategoryRouter (mocked handlers)")
class CategoryRouterMutationTest {

  private final KeywordToolDispatcher tools = mock(KeywordToolDispatcher.class);
  private final RouteResolver resolver = mock(RouteResolver.class);
  private final StrongAnswerService strong = mock(StrongAnswerService.class);
  private final LocalConfig localConfig = mock(LocalConfig.class);
  private final RouteHandler fast = handler(Role.FAST);
  private final RouteHandler brainiac = handler(Role.STRONG);
  private final RouteHandler rag = handler(Role.RAG);
  private final RouteHandler code = handler(Role.CODE);
  private final List<String> pieces = new ArrayList<>();

  private static RouteHandler handler(final Role role) {
    final RouteHandler h = mock(RouteHandler.class);
    when(h.role()).thenReturn(role);
    when(h.label()).thenReturn(role.key());
    return h;
  }

  private CategoryRouter router(final boolean autoUpgrade) {
    when(tools.toolStep(any(), anyString(), anyString())).thenReturn(Optional.empty());
    return new CategoryRouter(
        List.of(fast, brainiac, rag, code), tools, resolver, strong, localConfig, autoUpgrade);
  }

  private static String traced(final Runnable call) {
    final AtomicReference<String> route = new AtomicReference<>();
    RequestTrace.during(
        null,
        "s",
        "OPENAI",
        "m",
        () -> {
          call.run();
          route.set(RequestTrace.seen().route());
        });
    return route.get();
  }

  private RouteDecision classifiedAs(final String category) {
    final RouteDecision d = plain("q", "s");
    final RouteDecision classified =
        d.afterToolStep()
            .classifiedAs(category, new PromptClassifier.Decision(category, "test", false));
    when(resolver.classified(any())).thenReturn(classified);
    return d;
  }

  @Test
  @DisplayName("fast: a tool answer is returned without the fast handler")
  void fastToolAnswer() {
    final CategoryRouter router = router(false);
    final RouteDecision d = plain("q", "s");
    when(tools.toolStep(d, "s", "q")).thenReturn(Optional.of("tool says"));
    assertEquals("tool says", router.fast(d, "s", "q"));
    verify(fast, never()).answer(any(), anyString(), anyString());
  }

  @Test
  @DisplayName("auto-upgrade to brainiac answers through StrongAnswerService, not the route")
  void upgradeToBrainiac() {
    final CategoryRouter router = router(true);
    final RouteDecision d = classifiedAs("brainiac");
    when(strong.generate(any(), eq("s"), eq("q"))).thenReturn("strong");
    assertEquals("strong", router.fastOrStrong(d, "s", "q"));
    verify(brainiac, never()).answer(any(), anyString(), anyString());
    verify(tools, times(1)).toolStep(any(), anyString(), anyString());
  }

  @Test
  @DisplayName("auto-upgrade classified fast: the fast handler, one tool step, traced fast")
  void upgradeStaysFast() {
    final CategoryRouter router = router(true);
    final RouteDecision d = classifiedAs("fast");
    when(fast.answer(any(), eq("s"), eq("q"))).thenReturn("quick");
    final String[] answer = new String[1];
    assertEquals("fast", traced(() -> answer[0] = router.fastOrStrong(d, "s", "q")));
    assertEquals("quick", answer[0]);
    verify(tools, times(1)).toolStep(any(), anyString(), anyString());
  }

  @Test
  @DisplayName("route traces its category")
  void routeTraced() {
    final CategoryRouter router = router(false);
    when(code.answer(any(), eq("s"), eq("q"))).thenReturn("code");
    assertEquals("code", traced(() -> router.route(plain("q", "s"), "code", "s", "q")));
  }

  @Test
  @DisplayName("a streamed RAG miss is traced as brainiac and streamed by it")
  void streamedRagMiss() {
    final CategoryRouter router = router(false);
    when(rag.streams()).thenReturn(true);
    when(brainiac.streams()).thenReturn(true);
    doThrow(new RagRouteHandler.NoDocuments()).when(rag).stream(
        any(), anyString(), anyString(), any());
    assertEquals(
        "brainiac", traced(() -> router.stream(plain("q", "s"), "rag", "s", "q", pieces::add)));
    verify(brainiac).stream(any(), eq("s"), eq("q"), any());
  }
}
