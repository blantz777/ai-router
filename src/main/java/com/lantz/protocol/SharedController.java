package com.lantz.protocol;

import com.lantz.protocol.anthropic.AnthropicService;
import com.lantz.protocol.openai.OpenAiService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Shared protocol endpoints that span multiple wire formats.
 *
 * <p>Currently owns {@code GET /v1/models}, which must be reachable regardless of which
 * individual protocol controllers are enabled.  When both Anthropic and OpenAI controllers
 * are enabled the response format is chosen by inspecting the request headers; when only
 * one is enabled its format is used unconditionally.</p>
 *
 * <p>Enabled whenever at least one of the Anthropic or OpenAI controllers is active.
 * Both service dependencies are optional ({@code required = false}) so the controller
 * boots cleanly in any single-protocol configuration.</p>
 *
 * <p>Note: do NOT add {@code @ConditionalOnMissingClass} referencing this class itself —
 * the class is always on the classpath, so that annotation would permanently suppress
 * registration.  Override support will be handled via {@code @ConditionalOnMissingBean}
 * when this class is extracted into the {@code com.lantz:protocol} library.</p>
 */
// TODO fix with the note above later
@RestController
@ConditionalOnExpression(
        "${wire.enable.anthropic.controller:false} || ${wire.enable.openai.controller:false}")
public class SharedController {

    /** Creates a {@code SharedController}; service dependencies are injected by Spring. */
    public SharedController() {}

    /** Present when {@code wire.enable.anthropic.controller=true}. */
    @Autowired(required = false)
    private AnthropicService anthropicService;

    /** Present when {@code wire.enable.openai.controller=true}. */
    @Autowired(required = false)
    private OpenAiService openAiService;

    /**
     * Returns the cluster model catalogue.
     *
     * <p>Response format is chosen by header:</p>
     * <ul>
     *   <li>{@code x-api-key} present → Anthropic wire format with {@code claude-} prefixed
     *       model IDs (required by Claude Code's model picker).</li>
     *   <li>All other requests → OpenAI wire format.</li>
     * </ul>
     *
     * <p>Falls back to whichever service is available when the other is disabled.</p>
     *
     * @param req the incoming HTTP request (inspected for {@code x-api-key} header)
     * @return a {@code 200 OK} response containing the model catalogue in the appropriate format
     */
    @GetMapping(value = "/v1/models", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listModels(HttpServletRequest req) {
        boolean hasApiKey = req.getHeader("x-api-key") != null;

        if (hasApiKey && anthropicService != null) {
            return anthropicService.handleListModels();
        }
        if (openAiService != null) {
            return openAiService.handleListModels();
        }
        // Fallback: only Anthropic is enabled but client didn't send x-api-key
        if (anthropicService != null) {
            return anthropicService.handleListModels();
        }
        return ResponseEntity.notFound().build();
    }
}
