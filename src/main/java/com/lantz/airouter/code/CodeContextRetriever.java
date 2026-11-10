package com.lantz.airouter.code;

import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.query.Query;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Component;

/**
 * Gives the planner and coder agents the user's own code that matches their prompt ({@code
 * cluster.code-search.context.*}). The score bar is high, so a prompt about something else gets no
 * code at all; test code is left out. A failed search adds nothing rather than failing the answer.
 */
@Component
@ConditionalOnBooleanProperty(name = "cluster.code-search.enabled", matchIfMissing = true)
public class CodeContextRetriever implements ContentRetriever {

  private static final Logger log = LoggerFactory.getLogger(CodeContextRetriever.class);

  private final CodeSearchService search;
  private final CodeSearchProperties properties;

  /**
   * Creates the retriever.
   *
   * @param search the code search
   * @param properties supplies {@code context.*}
   */
  public CodeContextRetriever(
      final CodeSearchService search, final CodeSearchProperties properties) {
    this.search = search;
    this.properties = properties;
  }

  @Override
  public List<Content> retrieve(final Query query) {
    final CodeSearchProperties.Context context = properties.getContext();
    if (!context.isEnabled()) return List.of();
    try {
      final List<CodeSearchService.CodeHit> hits =
          search.search(query.text(), null, false, context.getMaxResults(), context.getMinScore());
      if (!hits.isEmpty()) {
        log.info(
            "Code context: {} chunk(s) — {}",
            hits.size(),
            hits.stream().map(CodeSearchService::location).toList());
      }
      return hits.stream().map(CodeContextRetriever::content).toList();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return List.of();
    } catch (Exception e) {
      log.warn("Code context: search failed — {}", e.getMessage());
      return List.of();
    }
  }

  private static Content content(final CodeSearchService.CodeHit hit) {
    final StringBuilder text =
        new StringBuilder("From the user's code: ").append(CodeSearchService.location(hit));
    if (!hit.summary().isEmpty()) text.append('\n').append(hit.summary());
    text.append("\n```").append(hit.language()).append('\n').append(hit.code()).append("\n```");
    return Content.from(TextSegment.from(text.toString()));
  }
}
