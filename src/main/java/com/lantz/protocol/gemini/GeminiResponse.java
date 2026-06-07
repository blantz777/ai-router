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
 *
 * @param candidates    list of response candidates (always one in this router's output)
 * @param usageMetadata token-count summary required by the Gemini CLI SDK
 */
public record GeminiResponse(
        List<Candidate> candidates,
        @JsonProperty("usageMetadata") UsageMetadata usageMetadata
) {

    /**
     * A single response candidate.
     *
     * @param content      the generated content
     * @param finishReason the reason generation stopped (e.g. {@code "STOP"})
     * @param index        zero-based candidate index
     */
    public record Candidate(Content content, String finishReason, int index) {
        /**
         * The content of a candidate response.
         *
         * @param role  the model role (always {@code "model"})
         * @param parts the text parts of the response
         */
        public record Content(String role, List<Part> parts) {
            /**
             * A text fragment within a {@link Content}.
             *
             * @param text the text content
             */
            public record Part(String text) {}
        }
    }

    /**
     * Token usage summary for the Gemini CLI SDK.
     *
     * @param promptTokenCount     approximate number of tokens in the prompt
     * @param candidatesTokenCount approximate number of tokens in the response
     * @param totalTokenCount      sum of prompt and candidates token counts
     */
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
