package com.lantz.airouter.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.lantz.airouter.classifier.PromptClassifier;
import com.lantz.airouter.provider.ProxyService;
import com.lantz.airouter.registry.BackendEntry;
import com.lantz.airouter.registry.BackendRegistry;
import com.lantz.airouter.registry.BackendType;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("RegistryDispatcher.stream (mocked collaborators)")
class RegistryDispatcherMutationTest {

  private final BackendRegistry backends = mock(BackendRegistry.class);
  private final ProxyService proxy = mock(ProxyService.class);
  private final CategoryRouter router = mock(CategoryRouter.class);
  private final FastStreamService fastStream = mock(FastStreamService.class);
  private final RegistryDispatcher dispatcher = new RegistryDispatcher(backends, proxy, router);
  private final List<String> pieces = new ArrayList<>();

  private static RouteDecision decision(final String model) {
    return new RouteDecision(
        "q",
        "s",
        model,
        null,
        "q",
        "q",
        new PromptClassifier.Decision("fast", "test", false),
        null,
        null,
        false,
        null,
        null,
        false);
  }

  private static BackendEntry openAi(final String id) {
    return new BackendEntry(id, "http://" + id, BackendType.OPENAI, "fast", "", id, "gpt", "60s");
  }

  @Test
  @DisplayName("an OpenAI-type backend is proxied even when the fast stream is wired")
  void openAiProxied() {
    dispatcher.setFastStream(fastStream);
    final BackendEntry b = openAi("cloud");
    when(backends.resolve("gpt-x")).thenReturn(List.of(b));
    when(proxy.forward("q", b, "gpt-x", "s")).thenReturn("proxied");
    dispatcher.stream(decision("gpt-x"), "s", List.of(), List.of(), pieces::add);
    assertEquals(List.of("proxied"), pieces);
    verifyNoInteractions(fastStream);
  }

  @Test
  @DisplayName("a failure the request caused doesn't mark the backend unhealthy")
  void requestFailureKeepsBackend() {
    final BackendEntry b = openAi("cloud");
    when(backends.resolve("gpt-x")).thenReturn(List.of(b));
    when(proxy.forward("q", b, "gpt-x", "s"))
        .thenThrow(new IllegalStateException("prompt too long for the context window"));
    when(router.fastOrStrong(any(), anyString(), anyString())).thenReturn("fallback");
    dispatcher.stream(decision("gpt-x"), "s", List.of(), List.of(), pieces::add);
    assertEquals(List.of("fallback" + RegistryDispatcher.downgradeNote("gpt-x")), pieces);
    verify(backends, never()).markUnhealthy(anyString());
  }
}
