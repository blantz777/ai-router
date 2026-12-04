package com.lantz.airouter.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Spring {@code @ConfigurationProperties} binding for all {@code qdrant.*} entries in {@code
 * application.properties}.
 *
 * <p>Covers host/port/credentials and query tuning for the shared Qdrant gRPC client.
 */
@Configuration
@ConfigurationProperties(prefix = "qdrant")
public class QdrantConfig {

  /** Creates the config; Spring populates its fields via {@code qdrant.*} property binding. */
  public QdrantConfig() {}

  /** Qdrant server hostname or IP address. */
  @Getter @Setter private String host = "";

  /** Qdrant gRPC port (typically 6334, not the REST port 6333). */
  @Getter @Setter private int port;

  /** Optional API key; left blank when Qdrant runs without authentication. */
  @Getter @Setter private String apiKey = "";

  /** Name of the Qdrant collection that holds the document embeddings. */
  @Getter @Setter private String collection = "";

  /** gRPC call timeout in seconds. Defaults to 30 if not specified in properties. */
  @Getter @Setter private int timeoutSeconds = 30;
}
