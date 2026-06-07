package com.lantz.airouter.registry;

/**
 * Mutable POJO that Spring's {@code @ConfigurationProperties} binds a single
 * {@code backends[N].*} block into.
 *
 * <p>After binding, call {@link #toConfig()} to get an immutable {@link BackendConfig}
 * for use at runtime.</p>
 *
 * <p>Property block example (in {@code application.properties}):
 * <pre>
 * backends[0].id=macpro
 * backends[0].url=http://10.0.1.250:11434
 * backends[0].type=ollama
 * backends[0].role=plan
 * backends[0].label=Mac Pro
 * backends[0].default-model=llama3.2
 * backends[0].timeout=180s
 * </pre>
 */
public class BackendProperties {

    /** Creates a {@code BackendProperties} with default values. */
    public BackendProperties() {}

    private String id;
    private String url;
    private String type          = "ollama";
    private String role          = "fast";
    private String apiKey        = "";
    private String label;
    private String defaultModel  = "";
    private String timeout       = "120s";

    // ── Getters ──────────────────────────────────────────────────────────────

    /**
     * Returns the unique backend identifier.
     * @return the backend ID
     */
    public String getId()           { return id; }
    /**
     * Returns the base URL of the backend.
     * @return the base URL
     */
    public String getUrl()          { return url; }
    /**
     * Returns the protocol type string (e.g. {@code "ollama"}).
     * @return the type string
     */
    public String getType()         { return type; }
    /**
     * Returns the routing role (e.g. {@code "plan"}, {@code "fast"}).
     * @return the role string
     */
    public String getRole()         { return role; }
    /**
     * Returns the API key, or blank for local backends.
     * @return the API key
     */
    public String getApiKey()       { return apiKey; }
    /**
     * Returns the display label; falls back to {@link #getId()} when not set.
     * @return the label
     */
    public String getLabel()        { return label != null ? label : id; }
    /**
     * Returns the default model name for warmup and agent wiring.
     * @return the model name
     */
    public String getDefaultModel() { return defaultModel; }
    /**
     * Returns the request timeout string (e.g. {@code "120s"}).
     * @return the timeout string
     */
    public String getTimeout()      { return timeout; }

    // ── Setters (required for @ConfigurationProperties binding) ──────────────

    /**
     * Sets the unique backend identifier.
     * @param id the backend ID
     */
    public void setId(String id)                   { this.id = id; }
    /**
     * Sets the base URL of the backend.
     * @param url the base URL
     */
    public void setUrl(String url)                 { this.url = url; }
    /**
     * Sets the protocol type string.
     * @param type the type string
     */
    public void setType(String type)               { this.type = type; }
    /**
     * Sets the routing role.
     * @param role the role string
     */
    public void setRole(String role)               { this.role = role; }
    /**
     * Sets the API key (blank for local backends).
     * @param apiKey the API key
     */
    public void setApiKey(String apiKey)           { this.apiKey = apiKey; }
    /**
     * Sets the human-readable display label.
     * @param label the label string
     */
    public void setLabel(String label)             { this.label = label; }
    /**
     * Sets the default model name.
     * @param m the model name
     */
    public void setDefaultModel(String m)          { this.defaultModel = m; }
    /**
     * Sets the request timeout string (e.g. {@code "120s"}).
     * @param timeout the timeout string
     */
    public void setTimeout(String timeout)         { this.timeout = timeout; }

    /**
     * Converts this mutable binding object to an immutable {@link BackendConfig}
     * for use at runtime.
     *
     * @return an immutable {@link BackendConfig} snapshot of this binding object
     * @throws IllegalArgumentException if {@code type} does not match a {@link BackendType} name
     */
    public BackendConfig toConfig() {
        return new BackendConfig(
                id,
                url,
                BackendType.valueOf(type.toUpperCase()),
                role   != null ? role   : "fast",
                apiKey != null ? apiKey : "",
                getLabel(),
                defaultModel != null ? defaultModel : "",
                timeout != null ? timeout : "120s"
        );
    }

    @Override
    public String toString() {
        return "BackendProperties{id='" + id + "', url='" + url
                + "', type='" + type + "', role='" + role + "'}";
    }
}
