package com.lantz.protocol.gemini;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lantz.protocol.interfaces.DispatchService;
import com.lantz.protocol.utils.SessionIdExtractor;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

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
     * Streaming variant — writes directly to {@link HttpServletResponse} so the Gemini CLI SDK
     * sees a clean {@code text/event-stream} body with no async emitter or header-commit races.
     */
    public void generateSse(String model, GeminiRequest body,
                             HttpServletRequest httpReq, HttpServletResponse httpResp) throws Exception {
        String sessionId = sessionIds.extractGemini(httpReq);
        String prompt    = adapter.toPrompt(body, false);
        log.info("GeminiService SSE: model={} sessionId={} prompt={} chars", model, sessionId, prompt.length());

        String reply = dispatch.dispatch(prompt, model, sessionId);
        log.info("GeminiService SSE dispatch complete: {} chars", reply.length());

        GeminiResponse response = adapter.toResponse(reply);
        String json = objectMapper.writeValueAsString(response);
        log.info("GeminiService SSE sending: {}", json.substring(0, Math.min(200, json.length())));

        httpResp.setContentType("text/event-stream");
        httpResp.setCharacterEncoding("UTF-8");
        httpResp.setHeader("Cache-Control", "no-cache");
        httpResp.setHeader("X-Accel-Buffering", "no");

        var writer = httpResp.getWriter();
        writer.write("data: " + json + "\n\n");
        writer.flush();
        log.info("GeminiService SSE written and flushed");
    }
}
