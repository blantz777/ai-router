package com.lantz.airouter.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lantz.airouter.agents.*;
import com.lantz.airouter.provider.ProxyService;
import com.lantz.airouter.registry.BackendRegistry;
import com.lantz.mcpserver.config.McpToolProvider;
import com.lantz.protocol.interfaces.LocalConfig;
import com.lantz.protocol.utils.ProtocolUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("ClusterService")
class ClusterServiceTest {

    @Mock private PlannerAgent    plannerAgent;
    @Mock private CoderAgent      coderAgent;
    @Mock private Critic1Agent    critic1Agent;
    @Mock private Critic2Agent    critic2Agent;
    @Mock private RagAgent        ragAgent;
    @Mock private FastAgent       fastAgent;
    @Mock private McpToolProvider mcpTools;
    @Mock private LocalConfig     localConfig;
    @Mock private ProtocolUtils   protocolUtils;
    @Mock private BackendRegistry backendRegistry;
    @Mock private ProxyService    proxyService;

    private ClusterService service;

    @BeforeEach
    void setUp() {
        service = new ClusterService(
                plannerAgent, coderAgent, critic1Agent, critic2Agent,
                ragAgent, fastAgent, mcpTools, localConfig, protocolUtils,
                new ObjectMapper(), backendRegistry, proxyService);
    }

    // ── dispatch ──────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("dispatch")
    class Dispatch {

        @BeforeEach
        void noToolMatch() {
            when(mcpTools.findMcpTool(anyString())).thenReturn(null);
        }

        @Test
        @DisplayName("routes planner alias to PlannerAgent")
        void routesToPlanner() {
            when(plannerAgent.plan(anyString(), anyString())).thenReturn("plan result");
            String result = service.dispatch("make a plan", "planner", "sess1");
            assertEquals("plan result", result);
            verify(plannerAgent).plan("sess1", "make a plan");
        }

        @Test
        @DisplayName("routes coder alias to CoderAgent")
        void routesToCoder() {
            when(coderAgent.code(anyString(), anyString())).thenReturn("code result");
            String result = service.dispatch("write code", "coder", "sess2");
            assertEquals("code result", result);
            verify(coderAgent).code("sess2", "write code");
        }

        @Test
        @DisplayName("routes rag alias to RagAgent")
        void routesToRag() {
            when(ragAgent.answer(anyString(), anyString())).thenReturn("rag result");
            String result = service.dispatch("what does the doc say", "rag", "sess3");
            assertEquals("rag result", result);
            verify(ragAgent).answer("sess3", "what does the doc say");
        }

        @Test
        @DisplayName("routes 'fast' alias to FastAgent")
        void routesFastToFastAgent() {
            when(localConfig.getDefaultModelName()).thenReturn("qwen2.5:7b");
            when(fastAgent.chat(anyString(), anyString())).thenReturn("fast result");
            String result = service.dispatch("hello", "fast", "sess4");
            assertEquals("fast result", result);
            verify(fastAgent).chat("sess4", "hello");
        }

        @Test
        @DisplayName("routes unknown model to FastAgent (registry miss)")
        void routesUnknownToFastAgent() {
            when(localConfig.getDefaultModelName()).thenReturn("qwen2.5:7b");
            when(fastAgent.chat(anyString(), anyString())).thenReturn("fast fallback");
            String result = service.dispatch("hello", "unknown-model-xyz", "sess5");
            assertEquals("fast fallback", result);
            verify(fastAgent).chat("sess5", "hello");
        }

        @Test
        @DisplayName("routes null model hint to FastAgent")
        void routesNullModelHint() {
            when(localConfig.getDefaultModelName()).thenReturn("qwen2.5:7b");
            when(fastAgent.chat(anyString(), anyString())).thenReturn("fast default");
            String result = service.dispatch("hello", null, "sess6");
            assertEquals("fast default", result);
        }

        @Test
        @DisplayName("generates random session id when sessionId is null")
        void generatesSessionIdWhenNull() {
            when(localConfig.getDefaultModelName()).thenReturn("qwen2.5:7b");
            when(fastAgent.chat(anyString(), anyString())).thenReturn("ok");
            service.dispatch("hello", null, null);
            verify(fastAgent).chat(argThat(id -> id != null && !id.isEmpty()), eq("hello"));
        }

        @Test
        @DisplayName("routes review alias to parallelCriticReview")
        void routesToReview() {
            when(critic1Agent.review(anyString(), anyString())).thenReturn("c1 review");
            when(critic2Agent.review(anyString(), anyString())).thenReturn("c2 review");
            String result = service.dispatch("review this code", "review", "sess7");
            assertTrue(result.contains("Critic 1"));
            assertTrue(result.contains("Critic 2"));
        }

        @Test
        @DisplayName("Claude model name routes to FastAgent (no alias entry)")
        void claudeModelRoutesToFastAgent() {
            when(localConfig.getDefaultModelName()).thenReturn("qwen2.5:7b");
            when(fastAgent.chat(anyString(), anyString())).thenReturn("fast response");
            String result = service.dispatch("hello", "claude-sonnet-4-6", "sess8");
            assertEquals("fast response", result);
            verify(fastAgent).chat("sess8", "hello");
            verifyNoInteractions(plannerAgent, coderAgent);
        }
    }

    // ── resolveSpecialistCategory ─────────────────────────────────────────────

    @Nested
    @DisplayName("resolveSpecialistCategory")
    class ResolveSpecialistCategory {

        @Test
        @DisplayName("returns category for specialist alias")
        void specialistAlias() {
            assertEquals("plan", service.resolveSpecialistCategory("planner"));
        }

        @Test
        @DisplayName("returns null for fast alias")
        void fastAlias() {
            assertNull(service.resolveSpecialistCategory("fast"));
        }

        @Test
        @DisplayName("returns null for auto alias")
        void autoAlias() {
            assertNull(service.resolveSpecialistCategory("auto"));
        }

        @Test
        @DisplayName("returns null for unknown alias")
        void unknownAlias() {
            assertNull(service.resolveSpecialistCategory("unknown-xyz"));
        }

        @Test
        @DisplayName("returns null when model hint is null")
        void nullModelHint() {
            assertNull(service.resolveSpecialistCategory(null));
        }

        @Test
        @DisplayName("returns null for Claude model name")
        void claudeModelName() {
            assertNull(service.resolveSpecialistCategory("claude-opus-4-6"));
        }

        @Test
        @DisplayName("all specialist aliases resolve correctly")
        void allSpecialistAliases() {
            assertAll(
                    () -> assertEquals("plan",   service.resolveSpecialistCategory("planner")),
                    () -> assertEquals("code",   service.resolveSpecialistCategory("coder")),
                    () -> assertEquals("review", service.resolveSpecialistCategory("review")),
                    () -> assertEquals("review", service.resolveSpecialistCategory("critic")),
                    () -> assertEquals("rag",    service.resolveSpecialistCategory("rag")),
                    () -> assertEquals("rag",    service.resolveSpecialistCategory("documents"))
            );
        }
    }

    // ── routeByCategory ───────────────────────────────────────────────────────

    @Nested
    @DisplayName("routeByCategory")
    class RouteByCategory {

        @Test
        @DisplayName("code category calls coderAgent")
        void codeCategory() {
            when(coderAgent.code("sid", "spec")).thenReturn("code out");
            assertEquals("code out", service.routeByCategory("code", "sid", "spec"));
        }

        @Test
        @DisplayName("plan category calls plannerAgent")
        void planCategory() {
            when(plannerAgent.plan("sid", "task")).thenReturn("plan out");
            assertEquals("plan out", service.routeByCategory("plan", "sid", "task"));
        }

        @Test
        @DisplayName("rag category calls ragAgent")
        void ragCategory() {
            when(ragAgent.answer("sid", "q")).thenReturn("rag out");
            assertEquals("rag out", service.routeByCategory("rag", "sid", "q"));
        }

        @Test
        @DisplayName("review category calls both critics in parallel")
        void reviewCategory() {
            when(critic1Agent.review("sid", "code")).thenReturn("c1");
            when(critic2Agent.review("sid", "code")).thenReturn("c2");
            String result = service.routeByCategory("review", "sid", "code");
            assertAll(
                    () -> assertTrue(result.contains("c1")),
                    () -> assertTrue(result.contains("c2"))
            );
        }

        @Test
        @DisplayName("unknown category falls back to fastAgent")
        void unknownCategory() {
            when(fastAgent.chat("sid", "hello")).thenReturn("fast out");
            assertEquals("fast out", service.routeByCategory("other", "sid", "hello"));
        }
    }

    // ── parallelCriticReview ──────────────────────────────────────────────────

    @Nested
    @DisplayName("parallelCriticReview")
    class ParallelCriticReview {

        @Test
        @DisplayName("merges critic1 and critic2 outputs into markdown report")
        void mergesOutputs() {
            when(critic1Agent.review("sid", "code")).thenReturn("correctness feedback");
            when(critic2Agent.review("sid", "code")).thenReturn("design feedback");
            String result = service.parallelCriticReview("sid", "code");
            assertAll(
                    () -> assertTrue(result.contains("Critic 1")),
                    () -> assertTrue(result.contains("correctness feedback")),
                    () -> assertTrue(result.contains("Critic 2")),
                    () -> assertTrue(result.contains("design feedback"))
            );
        }
    }

    // ── accessors ─────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("accessors")
    class Accessors {

        @Test
        @DisplayName("getShortAliases returns the static alias map")
        void getShortAliases() {
            Map<String, String> aliases = service.getShortAliases();
            assertAll(
                    () -> assertEquals("plan",   aliases.get("planner")),
                    () -> assertEquals("code",   aliases.get("coder")),
                    () -> assertEquals("review", aliases.get("critic")),
                    () -> assertEquals("review", aliases.get("review")),
                    () -> assertEquals("rag",    aliases.get("rag")),
                    () -> assertEquals("rag",    aliases.get("documents")),
                    () -> assertEquals("fast",   aliases.get("fast")),
                    () -> assertEquals("fast",   aliases.get("auto"))
            );
        }

        @Test
        @DisplayName("findMcpTool delegates to mcpTools")
        void findMcpTool() {
            when(mcpTools.findMcpTool("generate image of a cat")).thenReturn("generate_image");
            assertEquals("generate_image", service.findMcpTool("generate image of a cat"));
        }

        @Test
        @DisplayName("getMcpServerName delegates to mcpTools")
        void getMcpServerName() {
            when(mcpTools.mcpServerName()).thenReturn("private-cluster");
            assertEquals("private-cluster", service.getMcpServerName());
        }

        @Test
        @DisplayName("getMcpTools returns the provider")
        void getMcpTools() {
            assertSame(mcpTools, service.getMcpTools());
        }
    }
}
