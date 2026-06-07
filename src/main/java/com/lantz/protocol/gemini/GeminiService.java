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
 */
@Service
public class GeminiService {

    private static final Logger log = LoggerFactory.getLogger(GeminiService.class);

    private final DispatchService    dispatch;
    private final GeminiAdapter      adapter;
    private final SessionIdExtractor sessionIds;
    private final ObjectMapper       objectMapper;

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
     * Synchronous generation — used by the Gemini CLI's internal complexity scorer.
     * Routes to a scorer-specific session to prevent scorer exchanges from polluting
     * the user's conversation memory.
     */
    public GeminiResponse generate(String model, GeminiRequest body, HttpServletRequest httpReq) {
        String sessionId = sessionIds.extractGemini(httpReq) + ":scorer";
        String prompt    = adapter.toPrompt(body);
        log.info("GeminiService: model={} sessionId={} prompt={} chars", model, sessionId, prompt.length());
        String reply = dispatch.dispatch(prompt, model, sessionId);
        return adapter.toResponse(reply);
    }

    /**
     * Streaming variant — checks MCP tool predicates first (same as Ollama/Anthropic paths),
     * then falls back to FastAgent. Writes directly to {@link HttpServletResponse} to avoid
     * any async emitter buffering issues that cause the Gemini CLI SDK to reject the response.
     */
    public void generateSse(String model, GeminiRequest body,
                             HttpServletRequest httpReq, HttpServletResponse httpResp) throws Exception {
        String sessionId = sessionIds.extractGemini(httpReq);
        String prompt    = adapter.toPrompt(body, false);
        log.info("GeminiService SSE: model={} sessionId={} prompt={} chars", model, sessionId, prompt.length());

        String reply = dispatch.dispatch(prompt, model, sessionId);

        log.debug("GeminiService SSE dispatch complete: {} chars", reply.length());

        GeminiResponse response = adapter.toResponse(reply);
        String json = objectMapper.writeValueAsString(response);

        httpResp.setContentType("text/event-stream");
        httpResp.setCharacterEncoding("UTF-8");
        httpResp.setHeader("Cache-Control", "no-cache");
        httpResp.setHeader("X-Accel-Buffering", "no");

        var writer = httpResp.getWriter();
        writer.write("data: " + json + "\n\n");
        writer.flush();
        httpResp.flushBuffer();
    }
}
