package com.lantz.protocol.utils;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingClass;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;

/**
 * Derives a stable session ID from the incoming HTTP request using a per-client strategy.
 *
 * <ul>
 *   <li><strong>OpenWebUI</strong> — reads the {@code id} field from the OpenAI request body
 *       (set as the conversation ID before calling this method).</li>
 *   <li><strong>Claude Code / Anthropic format</strong> ({@code /v1/messages}) — computes
 *       {@code SHA-256(apiKey + ":" + hourBucket)} and uses the first 16 hex characters.
 *       Falls back to the client's remote IP when the key is the conventional placeholder
 *       {@code "local"}.</li>
 *   <li><strong>React / React Native apps</strong> — reads the {@code X-Session-Id} request header.</li>
 *   <li><strong>Continue.dev</strong> — returns {@code null}; Continue sends full message history
 *       in every request body so no server-side session memory is needed.</li>
 * </ul>
 */
@Component
@ConditionalOnMissingClass("com.lantz.protocol.SessionIdExtractor")
public class SessionIdExtractor {

    /** Creates a {@code SessionIdExtractor}. */
    public SessionIdExtractor() {}

    /**
     * Derives a stable session ID for the given request.
     *
     * @param req            the incoming HTTP request
     * @param conversationId the {@code id} field from the OpenAI request body (OpenWebUI),
     *                       or {@code null} if not present
     * @param apiKey         the raw {@code Authorization} header value, or {@code null}
     * @return a stable session identifier string, or {@code null} for Continue.dev clients
     */
    public String extract(HttpServletRequest req, String conversationId, String apiKey) {
        // React / RN apps send an explicit session header
        String xSessionId = req.getHeader("X-Session-Id");
        if (xSessionId != null && !xSessionId.isBlank()) {
            return "react:" + xSessionId;
        }

        // OpenWebUI sends the conversation id in the request body
        if (conversationId != null && !conversationId.isBlank()) {
            return "openwebui:" + conversationId;
        }

        // Anthropic format (Claude Code) — tie memory to the API key for one-hour buckets.
        // When the key is the conventional placeholder "local", fall back to the client's
        // remote IP so each machine still gets a distinct, stable session identity.
        String requestUri = req.getRequestURI();
        if (requestUri != null && requestUri.startsWith("/v1/messages")) {
            String keyPart = (apiKey != null && !apiKey.isBlank() && !"local".equalsIgnoreCase(apiKey))
                    ? apiKey
                    : req.getRemoteAddr();   // "local" key → identify by client IP instead
            String hourBucket = String.valueOf(Instant.now().getEpochSecond() / 3600);
            return "claude:" + sha256(keyPart + ":" + hourBucket).substring(0, 16);
        }

        // Continue.dev sends the full message history in each request body — no server-side memory needed
        return null;
    }

    /**
     * Derives a session ID for Gemini-format requests.
     *
     * <p>Prefers the {@code X-Session-Id} header when present. Falls back to the client's
     * remote IP address prefixed with {@code "gemini:"} since Gemini clients do not send a
     * persistent session token.</p>
     *
     * @param req the incoming HTTP request
     * @return a session identifier string, never {@code null}
     */
    public String extractGemini(HttpServletRequest req) {
        String xSession = req.getHeader("X-Session-Id");
        if (xSession != null && !xSession.isBlank()) return xSession;
        return "gemini:" + req.getRemoteAddr();
    }

    private String sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
