/*
 * Copyright (C) 2026 Brian Lantz
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later
 * version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY
 * WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
 * PARTICULAR PURPOSE. See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with
 * this program. If not, see <https://www.gnu.org/licenses/>.
 */
package net.blantz.airouter.config;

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
