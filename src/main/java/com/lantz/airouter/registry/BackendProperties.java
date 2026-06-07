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
 * </p>
 */
public class BackendProperties {

    private String id;
    private String url;
    private String type          = "ollama";
    private String role          = "fast";
    private String apiKey        = "";
    private String label;
    private String defaultModel  = "";
    private String timeout       = "120s";

    // ── Getters ──────────────────────────────────────────────────────────────

    public String getId()           { return id; }
    public String getUrl()          { return url; }
    public String getType()         { return type; }
    public String getRole()         { return role; }
    public String getApiKey()       { return apiKey; }
    public String getLabel()        { return label != null ? label : id; }
    public String getDefaultModel() { return defaultModel; }
    public String getTimeout()      { return timeout; }

    // ── Setters (required for @ConfigurationProperties binding) ──────────────

    public void setId(String id)                   { this.id = id; }
    public void setUrl(String url)                 { this.url = url; }
    public void setType(String type)               { this.type = type; }
    public void setRole(String role)               { this.role = role; }
    public void setApiKey(String apiKey)           { this.apiKey = apiKey; }
    public void setLabel(String label)             { this.label = label; }
    public void setDefaultModel(String m)          { this.defaultModel = m; }
    public void setTimeout(String timeout)         { this.timeout = timeout; }

    /**
     * Converts this mutable binding object to an immutable {@link BackendConfig}
     * for use at runtime.
     *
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
