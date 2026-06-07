package com.lantz.protocol.openai;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

/**
 * OpenAI Chat Completions endpoint — delegates all logic to {@link OpenAiService}.
 *
 * Endpoints
 * ─────────
 *   POST /v1/chat/completions — used by Continue.dev, React apps, and generic OpenAI clients
 *
 * Note: GET /v1/models is handled by {@link com.lantz.protocol.SharedController} so it
 * remains reachable even when only the Anthropic controller is enabled.
 */
@RestController
@ConditionalOnBooleanProperty(name = "wire.enable.openai.controller")
public class OpenAiController {

    private final OpenAiService service;

    /**
     * Creates an {@code OpenAiController} backed by the given service.
     *
     * @param service the service that handles all OpenAI protocol logic
     */
    public OpenAiController(OpenAiService service) {
        this.service = service;
    }

    /**
     * Handles {@code POST /v1/chat/completions}.
     * @param body the request body
     * @param req  the HTTP request
     * @return streaming SSE or single-shot JSON response
     */
    @PostMapping(value = "/v1/chat/completions", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Object chatCompletions(@RequestBody JsonNode body, HttpServletRequest req) {
        return service.handleChatCompletions(body, req);
    }
}
