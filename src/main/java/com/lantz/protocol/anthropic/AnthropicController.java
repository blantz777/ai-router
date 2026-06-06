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

    public AnthropicController(AnthropicService service) {
        this.service = service;
    }

    @PostMapping(value = "/v1/messages", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Object messages(@RequestBody JsonNode body, HttpServletRequest req) {
        return service.handleMessages(body, req);
    }
}
