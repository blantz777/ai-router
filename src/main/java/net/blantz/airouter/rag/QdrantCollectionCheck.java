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
package net.blantz.airouter.rag;

import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Collections.CollectionInfo;
import java.util.concurrent.TimeUnit;
import net.blantz.airouter.config.QdrantConfig;
import net.blantz.rag.CollectionCheck;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Checks once at startup that the Qdrant collection matches the embedding model the router searches
 * it with: same vector size and cosine distance.
 *
 * <p>The collection is written by ingest-watcher, a separate build. If the two ever disagree
 * (another embedding model on one side, a recreated collection), every search would silently return
 * nothing or noise; this turns that into one clear ERROR line in the router log. The comparison
 * itself is rag-common's {@link CollectionCheck}.
 */
@Component
public class QdrantCollectionCheck {

  private static final Logger log = LoggerFactory.getLogger(QdrantCollectionCheck.class);

  private final QdrantClient qdrantClient;
  private final AllMiniLmL6V2EmbeddingModel embeddingModel;
  private final QdrantConfig qdrantConfig;

  /**
   * Creates the check.
   *
   * @param qdrantClient the shared Qdrant client
   * @param embeddingModel the model queries are embedded with
   * @param qdrantConfig supplies the collection name
   */
  public QdrantCollectionCheck(
      final QdrantClient qdrantClient,
      final AllMiniLmL6V2EmbeddingModel embeddingModel,
      final QdrantConfig qdrantConfig) {
    this.qdrantClient = qdrantClient;
    this.embeddingModel = embeddingModel;
    this.qdrantConfig = qdrantConfig;
  }

  /** Runs the check after startup; never blocks or fails startup. */
  @EventListener(ApplicationReadyEvent.class)
  public void verify() {
    final String name = qdrantConfig.getCollection();
    try {
      final CollectionInfo info =
          qdrantClient.getCollectionInfoAsync(name).get(10, TimeUnit.SECONDS);
      final String problem = CollectionCheck.mismatch(info, embeddingModel.dimension());
      if (problem == null) {
        log.info(
            "Qdrant: collection '{}'{} matches the embedding model",
            name,
            net.blantz.rag.CollectionAlias.target(qdrantClient, name)
                .map(c -> " (alias of '" + c + "')")
                .orElse(""));
      } else {
        log.error("Qdrant: collection '{}' does not match the embedding model — {}", name, problem);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (Exception e) {
      log.warn("Qdrant: could not check collection '{}' — {}", name, e.getMessage());
    }
  }
}
