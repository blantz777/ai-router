package com.lantz.protocol.gemini;

import org.springframework.stereotype.Component;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Translates between the Gemini wire format and the router's plain-text prompt/response model.
 */
@Component
public class GeminiAdapter {

    /**
     * Flattens all {@link com.lantz.protocol.gemini.GeminiRequest.GeminiContent} parts from
     * the request into a single newline-joined string.
     *
     * @param req the parsed Gemini request
     * @return a plain-text prompt suitable for passing to {@link com.lantz.protocol.interfaces.DispatchService}
     */
    public String toPrompt(GeminiRequest req) {
        List<String> parts = new ArrayList<>();

        if (req.systemInstruction() != null && req.systemInstruction().parts() != null) {
            req.systemInstruction().parts().stream()
                .map(GeminiRequest.GeminiContent.Part::text)
                .filter(t -> t != null && !t.isBlank())
                .forEach(parts::add);
        }

        req.contents().stream()
            .flatMap(c -> c.parts().stream())
            .map(GeminiRequest.GeminiContent.Part::text)
            .filter(t -> t != null && !t.isBlank())
            .forEach(parts::add);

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
