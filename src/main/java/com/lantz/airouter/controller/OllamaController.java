package com.lantz.airouter.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.service.OllamaService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Ollama API endpoint — delegates all logic to {@link OllamaService}.
 *
 * Endpoints
 * ─────────
 *   POST /ollama/api/chat — used by OpenWebUI
 *   GET  /ollama/api/tags — model discovery (populates OpenWebUI's model dropdown)
 */
@RestController
public class OllamaController {

    private final OllamaService service;

    public OllamaController(OllamaService service) {
        this.service = service;
    }

    @PostMapping(value = "/ollama/api/chat",
                 consumes = MediaType.APPLICATION_JSON_VALUE,
                 produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> chat(@RequestBody JsonNode body, HttpServletRequest req) {
        return service.handleChat(body, req);
    }

    @GetMapping(value = "/ollama/api/version", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> version() {
        return service.handleVersion();
    }

    @GetMapping(value = "/ollama/api/tags", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> modelTags() {
        return service.handleModelTags();
    }
}
