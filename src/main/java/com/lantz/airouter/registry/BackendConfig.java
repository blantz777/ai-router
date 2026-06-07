package com.lantz.airouter.registry;

/**
 * Immutable runtime view of a configured backend source.
 *
 * <p>Produced by {@link BackendProperties#toConfig()} during Spring context
 * initialisation.  All fields are non-null after construction.</p>
 *
 * @param id           unique backend identifier used as the key in the health map
 *                     (e.g. {@code "macpro"}, {@code "groq"})
 * @param url          base URL of the backend (e.g. {@code "http://10.0.1.250:11434"})
 * @param type         protocol family; determines model discovery and request forwarding
 * @param role         routing category for Ollama backends ({@code "plan"}, {@code "code"},
 *                     {@code "review"}, {@code "rag"}, {@code "fast"});
 *                     ignored for non-Ollama backends (they always go through ProxyService)
 * @param apiKey       auth token — blank for local Ollama, env-var value for cloud providers
 * @param label        human-readable display name shown in {@code GET /v1/models}
 * @param defaultModel the model name this backend's LangChain4j agent is configured for;
 *                     also the model warmed up at startup for Ollama backends
 * @param timeout      request timeout string in {@code "Ns"} format (e.g. {@code "120s"})
 */
public record BackendConfig(
        String      id,
        String      url,
        BackendType type,
        String      role,
        String      apiKey,
        String      label,
        String      defaultModel,
        String      timeout
) {}
