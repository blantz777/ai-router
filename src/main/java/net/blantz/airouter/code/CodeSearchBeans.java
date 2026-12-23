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
package net.blantz.airouter.code;

import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The code search's embedder and keyword index (cluster-build#26). */
@Configuration
@ConditionalOnBooleanProperty(name = "cluster.code-search.enabled", matchIfMissing = true)
public class CodeSearchBeans {

  private static final Logger log = LoggerFactory.getLogger(CodeSearchBeans.class);

  /** Creates the configuration. */
  public CodeSearchBeans() {}

  /**
   * The embedder: the reranker service's {@code /embed} when {@code embedder.url} is set, else the
   * router's MiniLM.
   *
   * @param properties the code search settings
   * @param minilm the router's in-process embedding model
   * @return the embedder
   */
  @Bean
  public CodeEmbedder codeEmbedder(
      final CodeSearchProperties properties, final AllMiniLmL6V2EmbeddingModel minilm) {
    final CodeSearchProperties.Embedder settings = properties.getEmbedder();
    final String url = settings.getUrl();
    if (url == null || url.isBlank()) {
      log.info("Code search: embedding with the router's MiniLM");
      return CodeEmbedder.of(minilm);
    }
    log.info("Code search: embedding with {}/embed", url.strip());
    return new TeiEmbedder(url.strip(), settings.getQueryPrefix(), settings.getTimeout());
  }

  /**
   * The keyword index, unless {@code keyword.enabled=false}.
   *
   * @param store the collection it reads
   * @return the index
   */
  @Bean
  @ConditionalOnBooleanProperty(name = "cluster.code-search.keyword.enabled", matchIfMissing = true)
  public CodeKeywordIndex codeKeywordIndex(final CodeIndexStore store) {
    return new CodeKeywordIndex(store);
  }
}
