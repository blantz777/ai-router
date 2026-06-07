package com.lantz.protocol.gemini;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.web.bind.annotation.*;

/**
 * Google Gemini API endpoints — delegates all logic to {@link GeminiService}.
 *
 * <p>Enabled when {@code wire.enable.gemini.controller=true} (default: disabled).</p>
 *
 * <p>Endpoints:</p>
 * <ul>
 *   <li>{@code POST /v1beta/models/{model}:generateContent} — synchronous generation</li>
 *   <li>{@code POST /v1beta/models/{model}:streamGenerateContent} — streaming generation
 *       (returns a single JSON response; true SSE streaming is not implemented)</li>
 * </ul>
 */
@RestController
@ConditionalOnBooleanProperty(name = "wire.enable.gemini.controller")
public class GeminiController {

    private final GeminiService geminiService;

    public GeminiController(GeminiService geminiService) {
        this.geminiService = geminiService;
    }

    /**
     * Handles {@code POST /v1beta/models/{model}:generateContent}.
     *
     * @param model   the Gemini model name from the path (used as the routing hint)
     * @param body    the parsed Gemini request body
     * @param httpReq the incoming HTTP request (used for session ID extraction)
     * @return the agent's reply wrapped in a {@link GeminiResponse}
     */
    @PostMapping("/v1beta/models/{model}:generateContent")
    public GeminiResponse generate(
            @PathVariable String model,
            @RequestBody  GeminiRequest body,
            HttpServletRequest httpReq) {
        return geminiService.generate(model, body, httpReq);
    }

    /**
     * Handles {@code POST /v1beta/models/{model}:streamGenerateContent}.
     *
     * <p>Writes the response synchronously as a single SSE event directly to the
     * {@link HttpServletResponse} output stream. Using the raw response avoids any
     * async-emitter buffering or header-commit ordering issues that can cause the
     * Gemini CLI SDK to treat a valid response as a failure and retry.</p>
     */
    @PostMapping(value = "/v1beta/models/{model}:streamGenerateContent",
                 produces = "text/event-stream")
    public void stream(
            @PathVariable String model,
            @RequestBody  GeminiRequest body,
            HttpServletRequest httpReq,
            HttpServletResponse httpResp) throws Exception {
        geminiService.generateSse(model, body, httpReq, httpResp);
    }
}
