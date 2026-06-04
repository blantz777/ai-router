package com.lantz.airouter.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.tools.FormatAdapter;
import com.lantz.airouter.memory.SessionIdExtractor;
import com.lantz.airouter.tools.DispatchService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;

/**
 * Handles the Ollama API wire format.
 *
 * Endpoints
 * ─────────
 *   POST /ollama/api/chat — used by OpenWebUI
 *   GET  /ollama/api/tags — model discovery (populates OpenWebUI's model dropdown)
 *
 * Note: OpenWebUI drives its own streaming; this controller always returns a
 * complete response. The Ollama chat endpoint does not implement SSE here.
 */
@RestController
public class OllamaController {

    private final DispatchService    dispatch;
    private final FormatAdapter      adapter;
    private final SessionIdExtractor sessionIdExtractor;
    private final ObjectMapper       mapper = new ObjectMapper();

    public OllamaController(DispatchService dispatch,
                             FormatAdapter adapter,
                             SessionIdExtractor sessionIdExtractor) {
        this.dispatch           = dispatch;
        this.adapter            = adapter;
        this.sessionIdExtractor = sessionIdExtractor;
    }

    @PostMapping(value = "/ollama/api/chat",
                 consumes = MediaType.APPLICATION_JSON_VALUE,
                 produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> chat(@RequestBody JsonNode body, HttpServletRequest req) {
        String prompt    = adapter.extractPrompt(body, FormatAdapter.Format.OLLAMA);
        String model     = adapter.extractModel(body);
        String convId    = adapter.extractConversationId(body);
        String sessionId = sessionIdExtractor.extract(req, convId, null);

        return ResponseEntity.ok(adapter.wrapOllama(
                dispatch.dispatch(prompt, model, sessionId), model));
    }

    /**
     * Returns all registry keys in Ollama model-list format so OpenWebUI can
     * populate its model dropdown. Setting size=0 is safe — OpenWebUI uses it
     * for display only and it does not affect routing.
     */
    @GetMapping(value = "/ollama/api/tags", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> modelTags() {
        ObjectNode root   = mapper.createObjectNode();
        ArrayNode  models = mapper.createArrayNode();
        String now = Instant.now().toString();
        dispatch.getModelAliasRegistry().keySet().stream().sorted().forEach(name -> {
            ObjectNode entry = mapper.createObjectNode();
            entry.put("name", name).put("model", name)
                 .put("modified_at", now).put("size", 0L)
                 .put("digest", "");
            entry.set("details", mapper.createObjectNode());
            models.add(entry);
        });
        root.set("models", models);
        return ResponseEntity.ok(root);
    }
}
