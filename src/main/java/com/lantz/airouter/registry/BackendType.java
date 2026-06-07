package com.lantz.airouter.registry;

/**
 * Protocol family of a backend source.
 *
 * <p>Determines how the {@link BackendRegistry} discovers available models
 * and how {@code ClusterService} dispatches requests to the backend.</p>
 *
 * <ul>
 *   <li>{@code OLLAMA}    — Ollama server; discovery via {@code GET /api/tags};
 *       requests routed through the appropriate LangChain4j {@code @AiService}.</li>
 *   <li>{@code OPENAI}    — OpenAI-compatible API (Groq, DeepSeek, Together AI,
 *       vLLM, LM Studio, real OpenAI…); discovery via {@code GET /v1/models};
 *       requests forwarded by {@code ProxyService} with a {@code Bearer} token.</li>
 *   <li>{@code ANTHROPIC} — Anthropic API; discovery via {@code GET /v1/models};
 *       requests forwarded by {@code ProxyService} with an {@code x-api-key} header.</li>
 *   <li>{@code GEMINI}    — Google Gemini API; discovery via {@code GET /v1beta/models};
 *       requests forwarded by {@code ProxyService} using Gemini wire format.</li>
 * </ul>
 */
public enum BackendType {
    /** Ollama server; discovery via {@code GET /api/tags}; routed through LangChain4j agents. */
    OLLAMA,
    /** OpenAI-compatible API (Groq, DeepSeek, vLLM…); discovery via {@code GET /v1/models}. */
    OPENAI,
    /** Anthropic API; discovery via {@code GET /v1/models}; forwarded with {@code x-api-key}. */
    ANTHROPIC,
    /** Google Gemini API; discovery via {@code GET /v1beta/models}; Gemini wire format. */
    GEMINI
}
