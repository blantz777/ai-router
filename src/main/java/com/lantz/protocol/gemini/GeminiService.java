package com.lantz.protocol.gemini;

import com.lantz.protocol.interfaces.DispatchService;
import com.lantz.protocol.utils.SessionIdExtractor;
import jakarta.servlet.http.HttpServletRequest;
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

    public GeminiService(DispatchService dispatch,
                         GeminiAdapter adapter,
                         SessionIdExtractor sessionIds) {
        this.dispatch   = dispatch;
        this.adapter    = adapter;
        this.sessionIds = sessionIds;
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
        String sessionId = sessionIds.extractGemini(httpReq);
        String prompt    = adapter.toPrompt(body);
        log.info("GeminiService: model={} sessionId={}", model, sessionId);
        String reply = dispatch.dispatch(prompt, model, sessionId);
        return adapter.toResponse(reply);
    }
}
