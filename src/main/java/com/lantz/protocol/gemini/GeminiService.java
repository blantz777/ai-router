package com.lantz.protocol.gemini;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lantz.protocol.interfaces.DispatchService;
import com.lantz.protocol.utils.SessionIdExtractor;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.concurrent.CompletableFuture;

/**
 * Business logic for the Google Gemini API wire format.
 *
 * <p>Extracts the prompt from a {@link GeminiRequest}, derives a session ID using the
 * Gemini-specific strategy in {@link com.lantz.protocol.utils.SessionIdExtractor#extractGemini},
 * dispatches to the appropriate cluster agent via {@link com.lantz.protocol.interfaces.DispatchService},
 * and wraps the plain-text response in a {@link GeminiResponse}.</p>
 *
 * <p>{@link GeminiController} is a thin HTTP delegate; all logic lives here.</p>
 */
@Service
public class GeminiService {

    private static final Logger log = LoggerFactory.getLogger(GeminiService.class);

    private final DispatchService dispatch;
    private final GeminiAdapter adapter;
    private final SessionIdExtractor sessionIds;
    private final ObjectMapper objectMapper;

    public GeminiService(DispatchService dispatch,
                         GeminiAdapter adapter,
                         SessionIdExtractor sessionIds,
                         ObjectMapper objectMapper) {
        this.dispatch     = dispatch;
        this.adapter      = adapter;
        this.sessionIds   = sessionIds;
        this.objectMapper = objectMapper;
    }

    /**
     * Processes a Gemini generation request.
     *
     * @param model   the model name extracted from the request path (used as the routing hint)
     * @param body    the parsed Gemini request body
     * @param httpReq the incoming HTTP request (used for session ID extraction)
     * @return the agent's reply wrapped in a {@link GeminiResponse}
     */
    public GeminiResponse generate(String model, GeminiRequest body, HttpServletRequest httpReq) {
        // Use a distinct session suffix so the complexity-scorer memory never leaks into
        // the user's conversation session (which uses the bare extractGemini() key).
        String sessionId = sessionIds.extractGemini(httpReq) + ":scorer";
        String prompt    = adapter.toPrompt(body);
        log.info("GeminiService: model={} sessionId={} prompt={} chars", model, sessionId, prompt.length());
        String reply = dispatch.dispatch(prompt, model, sessionId);
        return adapter.toResponse(reply);
    }

    /**
     * Streaming variant — returns an {@link SseEmitter} immediately (sending SSE headers
     * before inference starts) and completes it asynchronously when FastAgent finishes.
     * This prevents the Gemini CLI from timing out waiting for the first {@code data:} event.
     *
     * @param model   the model name from the request path
     * @param body    the parsed Gemini request body
     * @param httpReq the incoming HTTP request (session ID extracted synchronously)
     * @return an {@link SseEmitter} that emits one event containing the full response
     */
    public SseEmitter generateSse(String model, GeminiRequest body, HttpServletRequest httpReq) {
        // Extract session ID and prompt on the servlet thread before async hand-off
        String sessionId = sessionIds.extractGemini(httpReq);
        String prompt    = adapter.toPrompt(body, false);  // skip 30KB Gemini agent system prompt
        log.info("GeminiService SSE: model={} sessionId={}", model, sessionId);

        log.info("GeminiService SSE prompt: {} chars", prompt.length());

        SseEmitter emitter = new SseEmitter(300_000L);
        CompletableFuture.runAsync(() -> {
            try {
                String reply = dispatch.dispatch(prompt, model, sessionId);
                log.info("GeminiService SSE dispatch complete: {} chars reply", reply.length());
                GeminiResponse response = adapter.toResponse(reply);
                String json = objectMapper.writeValueAsString(response);
                log.info("GeminiService SSE sending: {}", json.substring(0, Math.min(200, json.length())));
                emitter.send(SseEmitter.event().data(json));
                log.info("GeminiService SSE send() OK — completing emitter");
                emitter.complete();
                log.info("GeminiService SSE emitter complete() done");
            } catch (Exception e) {
                log.error("GeminiService SSE async error: {}", e.getMessage(), e);
                emitter.completeWithError(e);
            }
        });

        return emitter;
    }
}
