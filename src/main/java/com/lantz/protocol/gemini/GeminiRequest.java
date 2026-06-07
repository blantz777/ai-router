package com.lantz.protocol.gemini;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Deserialization target for the Google Gemini {@code generateContent} /
 * {@code streamGenerateContent} request body.
 *
 * <p>Only the fields relevant to the router are mapped; all other Gemini request
 * fields are silently ignored by Jackson.</p>
 */
public record GeminiRequest(
    List<GeminiContent> contents,
    @JsonProperty("generationConfig") GenerationConfig generationConfig,
    @JsonProperty("systemInstruction") GeminiContent systemInstruction
) {
    public record GeminiContent(String role, List<Part> parts) {
        public record Part(String text) {}
    }
    public record GenerationConfig(
        Double temperature,
        @JsonProperty("maxOutputTokens") Integer maxOutputTokens
    ) {}
}
