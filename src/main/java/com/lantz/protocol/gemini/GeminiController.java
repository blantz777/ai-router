package com.lantz.protocol.gemini;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.ResponseEntity;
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
    private final ObjectMapper objectMapper;

    public GeminiController(GeminiService geminiService, ObjectMapper objectMapper) {
        this.geminiService = geminiService;
        this.objectMapper  = objectMapper;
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
     * <p>Returns the response as a single SSE event ({@code data: {json}\n\n}) so that
     * clients requesting {@code ?alt=sse} receive a valid {@code text/event-stream} body.
     * True token-level streaming is not implemented; the full reply is buffered first.</p>
     *
     * @param model   the Gemini model name from the path
     * @param body    the parsed Gemini request body
     * @param httpReq the incoming HTTP request
     * @return SSE-wrapped reply as {@code text/event-stream}
     */
    @PostMapping(value = "/v1beta/models/{model}:streamGenerateContent",
                 produces = "text/event-stream")
    public ResponseEntity<String> stream(
            @PathVariable String model,
            @RequestBody  GeminiRequest body,
            HttpServletRequest httpReq) throws JsonProcessingException {
        GeminiResponse response = geminiService.generate(model, body, httpReq);
        String json = objectMapper.writeValueAsString(response);
        return ResponseEntity.ok("data: " + json + "\n\n");
    }
}
