package com.lantz.protocol.gemini;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * Serialization model for the Google Gemini {@code generateContent} /
 * {@code streamGenerateContent} response.
 *
 * <p>Includes {@code usageMetadata} and {@code index} on each candidate — fields the
 * Gemini CLI SDK checks to confirm the stream is complete. Without {@code usageMetadata}
 * the client treats every SSE event as partial and retries indefinitely.</p>
 *
 * <p>Use the factory method {@link #of(String)} to build a response from a plain text string.</p>
 */
public record GeminiResponse(
        List<Candidate> candidates,
        @JsonProperty("usageMetadata") UsageMetadata usageMetadata
) {

    public record Candidate(Content content, String finishReason, int index) {
        public record Content(String role, List<Part> parts) {
            public record Part(String text) {}
        }
    }

    public record UsageMetadata(
            @JsonProperty("promptTokenCount")     int promptTokenCount,
            @JsonProperty("candidatesTokenCount") int candidatesTokenCount,
            @JsonProperty("totalTokenCount")      int totalTokenCount
    ) {}

    /**
     * Creates a {@link GeminiResponse} wrapping a single plain-text reply.
     * Token counts are approximated at 1 token per 4 characters.
     *
     * @param text the assistant's reply text
     * @return a {@code GeminiResponse} with one candidate, {@code finishReason="STOP"},
     *         and populated {@code usageMetadata}
     */
    public static GeminiResponse of(String text) {
        int outputTokens = Math.max(1, text.length() / 4);
        return new GeminiResponse(
            List.of(new Candidate(
                new Candidate.Content("model", List.of(new Candidate.Content.Part(text))),
                "STOP",
                0
            )),
            new UsageMetadata(0, outputTokens, outputTokens)
        );
    }
}
