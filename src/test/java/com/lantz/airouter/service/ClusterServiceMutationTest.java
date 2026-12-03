package com.lantz.airouter.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lantz.airouter.classifier.PromptClassifier;
import com.lantz.airouter.code.ProjectScope;
import com.lantz.airouter.config.LocalConfig;
import com.lantz.airouter.feedback.RequestTrace;
import com.lantz.airouter.memory.DurableMemory;
import com.lantz.airouter.rag.RagScope;
import com.lantz.airouter.utils.ProgressContext;
import com.lantz.protocol.backend.ChatEvent;
import com.lantz.protocol.backend.ChatRequest;
import com.lantz.protocol.backend.Protocol;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** {@link ClusterService} over a mocked {@link ChatRouting}. */
@DisplayName("ClusterService (mocked routing)")
class ClusterServiceMutationTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final ChatRouting routing = mock(ChatRouting.class);
  private final LocalConfig localConfig = mock(LocalConfig.class);
  private final FastStreamService fastStream = mock(FastStreamService.class);
  private final NativeToolService nativeTools = mock(NativeToolService.class);
  private final SpecialistCoalescer coalescer = mock(SpecialistCoalescer.class);
  private final List<ChatEvent> events = new ArrayList<>();

  private ClusterService service(final String ollamaFallback) {
    return service(ollamaFallback, List.of());
  }

  private ClusterService service(
      final String ollamaFallback, final List<PassthroughRoute> passthroughs) {
    when(routing.withSkills(anyString())).thenAnswer(inv -> inv.getArgument(0));
    when(routing.fastStreamModel(any())).thenReturn(Optional.empty());
    return new ClusterService(
        routing,
        passthroughs,
        localConfig,
        fastStream,
        new ToolCallSupport(),
        coalescer,
        nativeTools,
        ollamaFallback);
  }

  private static ChatRequest.Builder request(final Protocol protocol, final String prompt) {
    return ChatRequest.builder(protocol, prompt).sessionId("s");
  }

  private static JsonNode body(final String json) throws Exception {
    return MAPPER.readTree(json);
  }

  private static String newId() {
    return "rid-" + UUID.randomUUID();
  }

  private static JsonNode withId(final String id) throws Exception {
    return body("{\"metadata\":{\"request_id\":\"" + id + "\"}}");
  }

  private List<String> texts() {
    return events.stream()
        .filter(ChatEvent.Text.class::isInstance)
        .map(e -> ((ChatEvent.Text) e).text())
        .toList();
  }

  private static RouteDecision decision(final Role role, final String directTool) {
    return new RouteDecision(
        "q",
        "s",
        null,
        role,
        "q",
        "q",
        new PromptClassifier.Decision("fast", "test", false),
        directTool,
        null,
        false,
        null,
        null,
        false);
  }

  @SuppressWarnings("unchecked")
  private void fastStreams(final String token) {
    when(fastStream.stream(any(), anyList(), anyString(), anyList(), any(), any(Consumer.class)))
        .thenAnswer(
            inv -> {
              ((Consumer<String>) inv.getArgument(5)).accept(token);
              return 1;
            });
  }

  @Test
  @DisplayName("no ollama fallback configured (null): an unknown Ollama model streams live")
  void nullOllamaFallback() {
    final ClusterService service = service(null);
    when(routing.decide("q", null, "s")).thenReturn(decision(null, null));
    fastStreams("live");
    service.chat(request(Protocol.OLLAMA, "q").model("mystery").stream(true).build(), events::add);
    assertEquals(List.of("live"), texts());
    verify(routing, never()).streamByCategory(anyString(), anyString(), anyString(), any());
  }

  @Test
  @DisplayName("the ollama fallback category applies to Ollama clients only")
  void ollamaFallbackOllamaOnly() {
    final ClusterService service = service("rag");
    when(routing.decide("q", null, "s")).thenReturn(decision(null, null));
    fastStreams("live");
    service.chat(request(Protocol.OLLAMA, "q").model("mystery").stream(true).build(), events::add);
    verify(routing).streamByCategory(eq("rag"), eq("s"), eq("q"), any());
    service.chat(request(Protocol.OPENAI, "q").model("mystery").stream(true).build(), events::add);
    assertEquals(List.of("live"), texts());
  }

  @Test
  @DisplayName("native tool calls are traced as native-tools")
  void nativeToolsTraced() throws Exception {
    final ClusterService service = service("");
    final ChatRequest r = request(Protocol.OPENAI, "q").rawBody(withId(newId())).build();
    when(nativeTools.handles(r)).thenReturn(true);
    service.chat(r, events::add);
    verify(nativeTools).answer(eq(r), any());
    assertEquals(
        "native-tools",
        RequestTrace.find(r.rawBody().at("/metadata/request_id").asText()).orElseThrow().route());
  }

  @Test
  @DisplayName("a structured-output request is answered by its service, traced as structured")
  void structuredOutput() throws Exception {
    final ClusterService service = service("");
    final StructuredOutputService structured = mock(StructuredOutputService.class);
    service.setStructuredOutput(structured);
    final String id = newId();
    final ChatRequest json = request(Protocol.OPENAI, "q").rawBody(withId(id)).build();
    when(structured.handles(json)).thenReturn(true);
    service.chat(json, events::add);
    verify(structured).answer(eq(json), any());
    verify(routing, never()).dispatch(anyString(), any(), anyString());
    assertEquals("structured", RequestTrace.find(id).orElseThrow().route());

    when(routing.dispatch("plain", null, "s")).thenReturn("answer");
    service.chat(request(Protocol.OPENAI, "plain").build(), events::add);
    assertEquals(List.of("answer"), texts());
  }

  @Test
  @DisplayName("a memory command is answered, recorded and traced; never for auxiliary calls")
  void memoryCommand() throws Exception {
    final ClusterService service = service("");
    final DurableMemory durable = mock(DurableMemory.class);
    service.setDurableMemory(durable);
    when(durable.command("remember x")).thenReturn(Optional.of("Noted."));
    final String id = newId();
    service.chat(request(Protocol.OPENAI, "remember x").rawBody(withId(id)).build(), events::add);
    assertEquals(List.of(new ChatEvent.Text("Noted."), new ChatEvent.Done(0)), events);
    verify(routing).record("remember x", "Noted.", "s");
    assertEquals("memory", RequestTrace.find(id).orElseThrow().route());

    events.clear();
    when(routing.dispatch("remember x", null, "s:scorer")).thenReturn("scored");
    service.chat(
        request(Protocol.GEMINI, "remember x").flag(ChatRequest.Flag.AUXILIARY).build(),
        events::add);
    assertEquals(List.of("scored"), texts());
    verify(durable).command("remember x");
  }

  @Test
  @DisplayName("scopes are cleared only when they were set")
  void scopesClearedOnlyWhenSet() throws Exception {
    final ClusterService service = service("");
    final ProjectScope projects = mock(ProjectScope.class);
    final RagScope ragScope = mock(RagScope.class);
    service.setProjectScope(projects);
    service.setRagScope(ragScope);
    when(routing.dispatch(anyString(), any(), anyString())).thenReturn("a");

    // No body: nothing to scope.
    service.chat(request(Protocol.OPENAI, "q").build(), events::add);
    verify(projects).set("s", null);
    verify(projects, never()).clear(anyString());
    verify(ragScope, never()).clear(anyString());

    // A body whose project is a number and whose sources scope nothing.
    when(projects.set(eq("s"), any())).thenReturn(false);
    service.chat(
        request(Protocol.OPENAI, "q").rawBody(body("{\"metadata\":{\"project\":7}}")).build(),
        events::add);
    verify(projects, never()).clear(anyString());
    verify(projects, never()).set("s", "7");

    // Both set: both cleared.
    when(projects.set("s", "Ai-router")).thenReturn(true);
    when(ragScope.set(eq("s"), any())).thenReturn(true);
    service.chat(
        request(Protocol.OPENAI, "q")
            .rawBody(body("{\"metadata\":{\"project\":\"Ai-router\",\"rag_sources\":[\"x\"]}}"))
            .build(),
        events::add);
    verify(projects).clear("s");
    verify(ragScope).clear("s");
  }

  @Test
  @DisplayName("a non-streamed request leaves the caller's progress sink alone")
  void progressKeptForNonStreamed() {
    final ClusterService service = service("");
    when(routing.dispatch(anyString(), any(), anyString())).thenReturn("a");
    ProgressContext.set(message -> {});
    try {
      service.chat(request(Protocol.OPENAI, "q").build(), events::add);
      assertTrue(ProgressContext.isSet());
    } finally {
      ProgressContext.clear();
    }
  }

  @Test
  @DisplayName("the request id is a textual metadata.request_id; others aren't kept")
  void requestIds() throws Exception {
    final ClusterService service = service("");
    when(routing.dispatch(anyString(), any(), anyString())).thenReturn("a");
    final String id = newId();
    service.chat(request(Protocol.OPENAI, "q").rawBody(withId(id)).build(), events::add);
    assertTrue(RequestTrace.find(id).isPresent());
    final long number = Math.abs(UUID.randomUUID().getMostSignificantBits() % 1_000_000_000L);
    service.chat(
        request(Protocol.OPENAI, "q")
            .rawBody(body("{\"metadata\":{\"request_id\":" + number + "}}"))
            .build(),
        events::add);
    assertFalse(RequestTrace.find(Long.toString(number)).isPresent());
  }

  @Test
  @DisplayName("a request without a session gets a fresh one")
  void freshSession() {
    final ClusterService service = service("");
    when(routing.dispatch(anyString(), any(), anyString())).thenReturn("a");
    service.chat(ChatRequest.builder(Protocol.OPENAI, "q").build(), events::add);
    verify(routing).dispatch(eq("q"), isNull(), anyString());
    verify(routing, never()).dispatch(eq("q"), isNull(), eq("null"));
  }

  @Test
  @DisplayName("a structured-output stream resolves the alias only, without classifying")
  void structuredStream() {
    final ClusterService service = service("");
    when(routing.resolveSpecialistCategory("code")).thenReturn("code");
    service.chat(
        request(Protocol.OPENAI, "q").model("code").stream(true)
            .flag(ChatRequest.Flag.STRUCTURED_OUTPUT)
            .build(),
        events::add);
    verify(routing).streamByCategory(eq("code"), eq("s"), eq("q"), any());
    verify(routing, never()).resolveStreamingCategory(any(), anyString(), anyString());
  }

  @Test
  @DisplayName("only Claude Code's specialist streams are coalesced")
  void coalescedForAnthropicOnly() {
    final ClusterService service = service("");
    when(routing.resolveStreamingCategory("code", "q", "s")).thenReturn("code");
    service.chat(request(Protocol.OPENAI, "q").model("code").stream(true).build(), events::add);
    verify(coalescer, never()).stream(anyString(), any(), any());
    verify(routing).streamByCategory(eq("code"), eq("s"), eq("q"), any());
    service.chat(request(Protocol.ANTHROPIC, "q").model("code").stream(true).build(), events::add);
    verify(coalescer).stream(eq("s:code"), any(), any());
  }

  @Test
  @DisplayName("a known model: a registry model streams, an alias is dispatched whole")
  void knownModels() {
    final ClusterService service = service("");
    when(routing.isKnownModel(anyString())).thenReturn(true);
    when(routing.decide("q", "llama", "s")).thenReturn(decision(null, null));
    service.chat(request(Protocol.OPENAI, "q").model("llama").stream(true).build(), events::add);
    verify(routing).streamRegistry(any(), eq("s"), anyList(), anyList(), any());
    verify(routing, never()).dispatch(anyString(), anyString(), anyString());

    when(routing.decide("q", "groq", "s")).thenReturn(decision(Role.GROQ, null));
    when(routing.dispatch("q", "groq", "s")).thenReturn("whole");
    service.chat(request(Protocol.OPENAI, "q").model("groq").stream(true).build(), events::add);
    assertEquals(List.of("whole"), texts());
  }

  @Test
  @DisplayName("the live fast stream is traced with its route and model")
  void fastStreamTraced() throws Exception {
    final ClusterService service = service("");
    when(localConfig.getDefaultModelName()).thenReturn("qwen-fast");
    when(routing.decide("q", null, "s")).thenReturn(decision(null, null));
    fastStreams("live");
    final String id = newId();
    service.chat(
        request(Protocol.OPENAI, "q").stream(true).rawBody(withId(id)).build(), events::add);
    final RequestTrace.Trace trace = RequestTrace.find(id).orElseThrow();
    assertEquals("fast-stream", trace.route());
    assertEquals(List.of("qwen-fast"), trace.models());
  }

  @Test
  @DisplayName("passthrough: the first route that takes the body; none without a body")
  void passthrough() throws Exception {
    final PassthroughRoute route = mock(PassthroughRoute.class);
    final ClusterService service = service("", List.of(route));
    final JsonNode raw = body("{\"model\":\"vision\"}");
    final JsonNode answer = body("{\"ok\":true}");
    when(route.passthrough(raw, "vision")).thenReturn(Optional.of(answer));
    assertEquals(
        Optional.of(answer),
        service.passthrough(request(Protocol.OPENAI, "q").model("vision").rawBody(raw).build()));
    assertEquals(
        Optional.empty(),
        service.passthrough(request(Protocol.OPENAI, "q").model("vision").build()));
    verify(route, never()).passthrough(isNull(), any());
  }

  @Test
  @DisplayName("a fast-stream model from an Ollama client streams live despite the fallback")
  void ollamaFastModelStreamsLive() {
    final ClusterService service = service("rag");
    when(routing.fastStreamModel("qwen")).thenReturn(Optional.of("qwen"));
    when(routing.decide("q", null, "s")).thenReturn(decision(null, null));
    fastStreams("live");
    service.chat(request(Protocol.OLLAMA, "q").model("qwen").stream(true).build(), events::add);
    assertEquals(List.of("live"), texts());
    verify(routing, never()).streamByCategory(anyString(), anyString(), anyString(), any());
  }
}
