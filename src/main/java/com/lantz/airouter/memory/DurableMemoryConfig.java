package com.lantz.airouter.memory;

import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import java.nio.file.Path;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The durable memory bean ({@code memory.durable.*}; {@code enabled=false} removes it). */
@Configuration
public class DurableMemoryConfig {

  /** Creates the configuration. */
  public DurableMemoryConfig() {}

  /**
   * The store.
   *
   * @param embeddingModel the shared AllMiniLM model
   * @param file the JSON file
   * @param maxFacts most facts kept
   * @param maxInjected most facts added to a prompt
   * @param minScore similarity a fact needs to be added
   * @param forgetMinScore similarity "forget …" needs
   * @param maxChars longest fact kept
   * @return the store
   */
  @Bean
  @ConditionalOnProperty(prefix = "memory.durable", name = "enabled", matchIfMissing = true)
  public DurableMemory durableMemory(
      final AllMiniLmL6V2EmbeddingModel embeddingModel,
      @Value("${memory.durable.file:${user.home}/ai-env/router/memory/facts.json}")
          final String file,
      @Value("${memory.durable.max-facts:500}") final int maxFacts,
      @Value("${memory.durable.max-injected:3}") final int maxInjected,
      @Value("${memory.durable.min-score:0.45}") final double minScore,
      @Value("${memory.durable.forget-min-score:0.6}") final double forgetMinScore,
      @Value("${memory.durable.max-chars:500}") final int maxChars) {
    return new DurableMemory(
        Path.of(file),
        embeddingModel,
        new DurableMemory.Settings(maxFacts, maxInjected, minScore, forgetMinScore, maxChars),
        Clock.systemUTC());
  }
}
