package com.lantz.airouter.rag;

import com.lantz.airouter.config.QdrantConfig;
import com.lantz.rag.CollectionCheck;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Collections.CollectionInfo;
import java.util.concurrent.TimeUnit;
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
            com.lantz.rag.CollectionAlias.target(qdrantClient, name)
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
