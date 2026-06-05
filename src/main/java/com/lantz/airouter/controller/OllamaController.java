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
 * Endpoints (each mapped at both the prefixed and bare paths)
 * ─────────
 *   POST /ollama/api/chat  — used by OpenWebUI (string-concatenates the base URL)
 *   POST /api/chat         — used by the Ollama CLI (Go URL resolver strips /ollama)
 *   GET  /ollama/api/tags  — model list for OpenWebUI
 *   GET  /api/tags         — model list for Ollama CLI
 *   GET  /ollama/api/version
 *   GET  /api/version
 */
@RestController
public class OllamaController {

    private final OllamaService service;

    public OllamaController(OllamaService service) {
        this.service = service;
    }

    /**
     * The Ollama CLI sends {@code HEAD /} to verify it is talking to an Ollama-compatible
     * server before making any API calls.  Our dashboard serves HTML at {@code GET /},
     * which Spring's content-negotiation rejects with 406 when the CLI's Accept header
     * does not include text/html.  An explicit HEAD handler bypasses content negotiation
     * and returns 200 unconditionally.  The matching GET returns the plain-text string
     * the real Ollama server returns, satisfying any follow-up GET the CLI might make.
     */
    @PostMapping(value = {"/ollama/api/generate", "/api/generate"},
                 consumes = MediaType.APPLICATION_JSON_VALUE)
    public Object generate(@RequestBody JsonNode body, jakarta.servlet.http.HttpServletResponse res) {
        return service.handleGenerate(body, res);
    }

    @PostMapping(value = {"/ollama/api/me", "/api/me"},
                 produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> me() {
        return service.handleMe();
    }

    @RequestMapping(value = "/", method = RequestMethod.HEAD)
    public ResponseEntity<Void> ollamaHealthHead() {
        return ResponseEntity.ok().build();
    }

    @GetMapping(value = "/", produces = "text/plain")
    public ResponseEntity<String> ollamaHealth() {
        return ResponseEntity.ok("Ollama is running");
    }

    @PostMapping(value = {"/ollama/api/chat", "/api/chat"},
                 consumes = MediaType.APPLICATION_JSON_VALUE,
                 produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> chat(@RequestBody JsonNode body, HttpServletRequest req) {
        return service.handleChat(body, req);
    }

    @GetMapping(value = {"/ollama/api/version", "/api/version"},
                produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> version() {
        return service.handleVersion();
    }

    @GetMapping(value = {"/ollama/api/ps", "/api/ps"},
                produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> ps() {
        return service.handlePs();
    }

    @PostMapping(value = {"/ollama/api/show", "/api/show"},
                 consumes = MediaType.APPLICATION_JSON_VALUE,
                 produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> show(@RequestBody JsonNode body) {
        return service.handleShow(body);
    }

    @GetMapping(value = {"/ollama/api/tags", "/api/tags"},
                produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> modelTags() {
        return service.handleModelTags();
    }
}
