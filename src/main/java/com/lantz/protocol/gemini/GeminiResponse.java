package com.lantz.protocol.gemini;

import java.util.List;

/**
 * Serialization model for the Google Gemini {@code generateContent} response.
 *
 * <p>Mirrors the minimal subset of the Gemini response format required by the router:
 * a single {@link Candidate} carrying the assistant's text in its {@link Candidate.Content}
 * parts list, with {@code finishReason="STOP"}.</p>
 *
 * <p>Use the factory method {@link #of(String)} to build a response from a plain text string.</p>
 */
public record GeminiResponse(List<Candidate> candidates) {

    public record Candidate(Content content, String finishReason) {
        public record Content(String role, List<Part> parts) {
            public record Part(String text) {}
        }
    }

    /**
     * Creates a minimal {@link GeminiResponse} wrapping a single plain-text reply.
     *
     * @param text the assistant's reply text
     * @return a {@code GeminiResponse} with one candidate whose {@code finishReason} is
     *         {@code "STOP"} and whose content holds a single text part
     */
    public static GeminiResponse of(String text) {
        return new GeminiResponse(List.of(
            new Candidate(
                new Candidate.Content("model",
                    List.of(new Candidate.Content.Part(text))),
                "STOP"
            )
        ));
    }
}
