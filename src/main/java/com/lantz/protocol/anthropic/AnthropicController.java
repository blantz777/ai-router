package com.lantz.protocol.anthropic;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

/**
 * Anthropic Messages API endpoint — delegates all logic to {@link AnthropicService}.
 *
 * Endpoints
 * ─────────
 *   POST /v1/messages — used by Claude Code (stream:true) and compatible clients
 */
@RestController
@ConditionalOnBooleanProperty(name = "wire.enable.anthropic.controller")
public class AnthropicController {

    private final AnthropicService service;

    /**
     * Creates an {@code AnthropicController} backed by the given service.
     *
     * @param service the service that handles all Anthropic protocol logic
     */
    public AnthropicController(AnthropicService service) {
        this.service = service;
    }

    /**
     * Handles {@code POST /v1/messages} — delegates entirely to {@link AnthropicService}.
     *
     * @param body the parsed Anthropic messages request body
     * @param req  the raw HTTP request (used for session ID and API-key extraction)
     * @return a {@link org.springframework.http.ResponseEntity} for non-streaming requests,
     *         or an {@link org.springframework.web.servlet.mvc.method.annotation.SseEmitter}
     *         for streaming ({@code "stream":true}) requests
     */
    @PostMapping(value = "/v1/messages", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Object messages(@RequestBody JsonNode body, HttpServletRequest req) {
        return service.handleMessages(body, req);
    }
}
