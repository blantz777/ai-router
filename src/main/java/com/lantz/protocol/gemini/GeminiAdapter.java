package com.lantz.protocol.gemini;

import org.springframework.stereotype.Component;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Translates between the Gemini wire format and the router's plain-text prompt/response model.
 */
@Component
public class GeminiAdapter {

    /** Creates a {@code GeminiAdapter}. */
    public GeminiAdapter() {}

    // Strips <session_context>...</session_context> blocks injected by the Gemini CLI.
    // These contain workspace metadata (file trees, OS info) that bloat the prompt.
    private static final Pattern SESSION_CONTEXT =
            Pattern.compile("<session_context>.*?</session_context>\\s*", Pattern.DOTALL);

    /**
     * Flattens all {@link com.lantz.protocol.gemini.GeminiRequest.GeminiContent} parts from
     * the request into a single newline-joined string.
     *
     * @param req the parsed Gemini request
     * @return a plain-text prompt suitable for passing to {@link com.lantz.protocol.interfaces.DispatchService}
     */
    public String toPrompt(GeminiRequest req) {
        return toPrompt(req, true);
    }

    /**
     * Flattens the request into a plain-text prompt, optionally including the system instruction.
     *
     * @param req                      the parsed Gemini request
     * @param includeSystemInstruction when {@code true}, prepends the {@code systemInstruction}
     *        field (needed for the complexity-scorer on {@code generateContent}); when
     *        {@code false}, skips it (the Gemini CLI's 30 KB agent prompt on
     *        {@code streamGenerateContent} must be excluded or FastAgent stalls)
     * @return a plain-text prompt suitable for passing to the dispatch service
     */
    public String toPrompt(GeminiRequest req, boolean includeSystemInstruction) {
        List<String> parts = new ArrayList<>();

        if (includeSystemInstruction
                && req.systemInstruction() != null
                && req.systemInstruction().parts() != null) {
            req.systemInstruction().parts().stream()
                .map(GeminiRequest.GeminiContent.Part::text)
                .filter(t -> t != null && !t.isBlank())
                .forEach(parts::add);
        }

        // The Gemini protocol is stateless — the CLI sends the full conversation history on
        // every request. LangChain4j manages memory internally, so we only use the last
        // user-role turn to avoid re-injecting history that is already in the agent's memory.
        req.contents().stream()
            .filter(c -> "user".equals(c.role()))
            .reduce((first, second) -> second)  // last user turn only
            .ifPresent(last -> last.parts().stream()
                .map(GeminiRequest.GeminiContent.Part::text)
                .filter(t -> t != null && !t.isBlank())
                .map(t -> SESSION_CONTEXT.matcher(t).replaceAll(""))
                .filter(t -> !t.isBlank())
                .forEach(parts::add));

        return String.join("\n", parts);
    }

    /**
     * Wraps a plain-text reply in a {@link GeminiResponse}.
     *
     * @param text the agent's text response
     * @return a {@link GeminiResponse} with a single candidate
     */
    public GeminiResponse toResponse(String text) {
        return GeminiResponse.of(text);
    }
}
