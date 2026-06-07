package com.lantz.airouter.registry;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Spring {@code @ConfigurationProperties} container for the {@code backends[*].*}
 * property block in {@code application.properties}.
 *
 * <p>Each list entry corresponds to one configured backend source (Ollama node,
 * cloud API, etc.).  Entries are processed in declaration order; that order is
 * the failover-priority order used by {@link BackendRegistry#resolve}.</p>
 *
 * <p>Bound automatically by Spring Boot component scanning — no explicit
 * {@code @EnableConfigurationProperties} is required.</p>
 */
@Component
@ConfigurationProperties
public class BackendsConfiguration {

    private List<BackendProperties> backends = new ArrayList<>();

    // ── Getter / setter for @ConfigurationProperties binding ─────────────────

    public List<BackendProperties> getBackends() { return backends; }
    public void setBackends(List<BackendProperties> backends) { this.backends = backends; }

    // ── Convenience finders ───────────────────────────────────────────────────

    /**
     * Returns the first backend with the given {@code id}, if present.
     *
     * @param id backend identifier (e.g. {@code "macpro"}, {@code "groq"})
     */
    public Optional<BackendProperties> findById(String id) {
        return backends.stream()
                .filter(b -> id.equals(b.getId()))
                .findFirst();
    }

    /**
     * Returns the first backend with the given {@code role}, if present.
     * Useful for locating the canonical agent backend for a routing category.
     *
     * @param role one of {@code "plan"}, {@code "code"}, {@code "review"},
     *             {@code "rag"}, {@code "fast"}
     */
    public Optional<BackendProperties> findByRole(String role) {
        return backends.stream()
                .filter(b -> role.equals(b.getRole()))
                .findFirst();
    }

    /**
     * Returns all backends whose {@code type} matches the given value,
     * in declaration order.
     *
     * @param type backend type string (e.g. {@code "ollama"})
     */
    public List<BackendProperties> findByType(String type) {
        return backends.stream()
                .filter(b -> type.equalsIgnoreCase(b.getType()))
                .toList();
    }
}
