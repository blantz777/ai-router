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
package net.blantz.airouter.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import net.blantz.airouter.classifier.PromptClassifier;
import net.blantz.airouter.config.LocalConfig;
import net.blantz.airouter.feedback.RequestTrace;
import net.blantz.airouter.registry.BackendEntry;
import net.blantz.airouter.registry.BackendRegistry;
import net.blantz.airouter.registry.BackendType;
import net.blantz.mcpserver.config.McpToolProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** {@link ChatRouting} over mocked collaborators. */
@DisplayName("ChatRouting")
class ChatRoutingTest {

  private final RouteResolver resolver = mock(RouteResolver.class);
  private final CategoryRouter router = mock(CategoryRouter.class);
  private final RegistryDispatcher registry = mock(RegistryDispatcher.class);
  private final KeywordToolDispatcher tools = mock(KeywordToolDispatcher.class);
  private final ConversationMemoryService memory = mock(ConversationMemoryService.class);
  private final ReviewRouteHandler review = mock(ReviewRouteHandler.class);
  private final McpToolProvider mcpTools = mock(McpToolProvider.class);
  private final BackendRegistry backends = mock(BackendRegistry.class);
  private final LocalConfig localConfig = mock(LocalConfig.class);
  private final ChatRouting routing =
      new ChatRouting(
          resolver, router, registry, tools, memory, review, mcpTools, backends, localConfig);

  private static RouteDecision decision(final String hint, final Role role) {
    return new RouteDecision(
        "q",
        "s",
        hint,
        role,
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

  private static BackendEntry backend(final String url) {
    return new BackendEntry("b", url, BackendType.OLLAMA, "fast", "", "b", "m", "60s");
  }

  /** The route {@code call} records in a request trace. */
  private static String tracedRoute(final Runnable call) {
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

  @Test
  @DisplayName("no model hint: fastOrStrong, never the registry")
  void noHint() {
    final RouteDecision d = decision(null, null);
    when(resolver.resolve("q", null, "s")).thenReturn(d);
    when(router.fastOrStrong(d, "s", "q")).thenReturn("answer");
    assertEquals("answer", routing.dispatch("q", null, "s"));
    verify(registry, never()).dispatch(any(), anyString());
  }

  @Test
  @DisplayName("a registry model is dispatched to the registry and traced as such")
  void registryModel() {
    final RouteDecision d = decision("llama", null);
    when(resolver.resolve(eq("q"), eq("llama"), anyString())).thenReturn(d);
    when(registry.dispatch(eq(d), anyString())).thenReturn("proxied");
    final String[] answer = new String[1];
    assertEquals("registry", tracedRoute(() -> answer[0] = routing.dispatch("q", "llama", null)));
    assertEquals("proxied", answer[0]);
  }

  @Test
  @DisplayName("the fast alias goes to the fast route, traced as fast")
  void fastAlias() {
    final RouteDecision d = decision("fast", Role.FAST);
    when(resolver.resolve("q", "fast", "s")).thenReturn(d);
    when(tools.toolStep(d, "s", "q")).thenReturn(Optional.empty());
    when(router.fast(any(), eq("s"), eq("q"))).thenReturn("quick");
    final String[] answer = new String[1];
    assertEquals("fast", tracedRoute(() -> answer[0] = routing.dispatch("q", "fast", "s")));
    assertEquals("quick", answer[0]);
    verify(router, never()).route(any(), anyString(), anyString(), anyString());
  }

  @Test
  @DisplayName("streams trace their route; record writes memory")
  void tracesAndRecords() {
    final RouteDecision d = decision("llama", null);
    when(resolver.decisionFor("s", "q")).thenReturn(d);
    assertEquals("code", tracedRoute(() -> routing.streamByCategory("code", "s", "q", text -> {})));
    verify(router).stream(eq(d), eq("code"), eq("s"), eq("q"), any());
    assertEquals(
        "registry",
        tracedRoute(() -> routing.streamRegistry(d, "s", List.of(), List.of(), text -> {})));
    verify(registry).stream(eq(d), eq("s"), eq(List.of()), eq(List.of()), any());
    routing.record("q", "a", "s");
    verify(memory).recordToMemory("q", "a", "s");
  }

  @Test
  @DisplayName("fastStreamModel: the fast aliases, registry models on the fast node, else none")
  void fastStreamModel() {
    when(localConfig.getDefaultModelName()).thenReturn("qwen");
    when(localConfig.getDefaultModelUrl()).thenReturn("http://fast");
    when(backends.resolve("vision")).thenReturn(List.of(backend("http://fast")));
    when(backends.resolve("llama")).thenReturn(List.of(backend("http://fast")));
    when(backends.resolve("other")).thenReturn(List.of(backend("http://slow")));
    when(backends.resolve(" ")).thenReturn(List.of(backend("http://fast")));
    assertEquals(Optional.empty(), routing.fastStreamModel(null));
    assertEquals(Optional.empty(), routing.fastStreamModel(" "));
    assertEquals(Optional.of("qwen"), routing.fastStreamModel("fast"));
    assertEquals(Optional.of("qwen"), routing.fastStreamModel("auto"));
    assertEquals(Optional.empty(), routing.fastStreamModel("vision"));
    assertEquals(Optional.of("llama"), routing.fastStreamModel("llama"));
    assertEquals(Optional.empty(), routing.fastStreamModel("other"));
  }

  @Test
  @DisplayName("isKnownModel: an alias or a registry model")
  void knownModel() {
    when(backends.resolve("llama")).thenReturn(List.of(backend("http://x")));
    when(backends.resolve("nope")).thenReturn(List.of());
    when(backends.resolve("")).thenReturn(List.of(backend("http://x")));
    assertFalse(routing.isKnownModel(null));
    assertFalse(routing.isKnownModel(""));
    assertTrue(routing.isKnownModel("vision"));
    assertTrue(routing.isKnownModel("llama"));
    assertFalse(routing.isKnownModel("nope"));
    verify(backends, never()).resolve("vision");
  }

  @Test
  @DisplayName("findMcpTool: an empty prompt matches nothing without asking")
  void findMcpTool() {
    when(mcpTools.findMcpTool(anyString())).thenReturn("web_search");
    assertNull(routing.findMcpTool(""));
    verify(mcpTools, never()).findMcpTool(anyString());
    assertEquals("web_search", routing.findMcpTool("search the web"));
  }
}
