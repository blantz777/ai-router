package com.lantz.protocol.gemini;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Deserialization target for the Google Gemini {@code generateContent} /
 * {@code streamGenerateContent} request body.
 *
 * <p>Only the fields relevant to the router are mapped; all other Gemini request
 * fields are silently ignored by Jackson.</p>
 *
 * @param contents          ordered list of conversation turns
 * @param generationConfig  optional sampling parameters (temperature, max tokens)
 * @param systemInstruction optional system-prompt turn prepended to the conversation
 */
public record GeminiRequest(
    List<GeminiContent> contents,
    @JsonProperty("generationConfig") GenerationConfig generationConfig,
    @JsonProperty("systemInstruction") GeminiContent systemInstruction
) {
    /**
     * A single turn in the conversation.
     *
     * @param role  the role of this turn (e.g. {@code "user"} or {@code "model"})
     * @param parts the text parts that make up this turn
     */
    public record GeminiContent(String role, List<Part> parts) {
        /**
         * A single text fragment within a {@link GeminiContent} turn.
         *
         * @param text the text content
         */
        public record Part(String text) {}
    }
    /**
     * Optional sampling parameters for the generation request.
     *
     * @param temperature     controls output randomness (0.0–1.0); {@code null} uses the model default
     * @param maxOutputTokens maximum tokens to generate; {@code null} uses the model default
     */
    public record GenerationConfig(
        Double temperature,
        @JsonProperty("maxOutputTokens") Integer maxOutputTokens
    ) {}
}
