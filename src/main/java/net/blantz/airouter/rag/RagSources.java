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

import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.rag.content.Content;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.blantz.rag.RagContract;
import org.jspecify.annotations.Nullable;

/**
 * The "Sources:" line under a RAG answer (Ai-router#23): the documents the retrieved chunks came
 * from, in retrieval order (best first), at most {@link #MAX}, one per document. A document is
 * named by its file name without the extension; an {@code index.*} page by its folder, and an RSS
 * feed file by its source. A chunk with a {@code link} (RSS items) links to it; the others name
 * their source. Chunks without a path (RagAgent's "no matching document" line) are left out.
 */
public final class RagSources {

  /**
   * What RagAgent is given when no knowledge-base chunk survived retrieval and reranking; the RAG
   * route then hands the question on instead ({@code RagRouteHandler.NoDocuments}).
   */
  public static final String NO_MATCHING_DOCUMENTS =
      "No document in the knowledge base matched this question.";

  /** Most documents listed. */
  static final int MAX = 5;

  private RagSources() {}

  /**
   * The sources line for a list of retrieved contents.
   *
   * @param contents what the retriever gave the model, or {@code null}
   * @return {@code "\n\n**Sources:** …"}, or {@code ""} when no content has a path
   */
  public static String line(final @Nullable List<Content> contents) {
    if (contents == null) return "";
    final Map<String, String> byPath = new LinkedHashMap<>();
    for (final Content c : contents) {
      if (c == null || c.textSegment() == null) continue;
      final Metadata meta = c.textSegment().metadata();
      final String path = meta.getString(RagContract.PATH);
      if (path == null || path.isBlank() || byPath.containsKey(path)) continue;
      byPath.put(path, entry(path, meta));
      if (byPath.size() == MAX) break;
    }
    return byPath.isEmpty() ? "" : "\n\n**Sources:** " + String.join("; ", byPath.values());
  }

  private static String entry(final String path, final Metadata meta) {
    final String title = title(path, meta.getString(RagContract.SOURCE));
    final String link = meta.getString(RagContract.LINK);
    if (link != null && (link.startsWith("https://") || link.startsWith("http://"))) {
      return "["
          + title.replace("]", ")").replace("[", "(")
          + "]("
          + link.replace(")", "%29")
          + ")";
    }
    final String source = meta.getString(RagContract.SOURCE);
    return source == null || source.isBlank() || source.equals(title)
        ? title
        : title + " (" + source + ")";
  }

  /** A document's name from its path. */
  static String title(final String path, final String source) {
    final String[] parts = path.split("/");
    final String file = parts[parts.length - 1];
    final int dot = file.lastIndexOf('.');
    final String ext = dot > 0 ? file.substring(dot + 1).toLowerCase(java.util.Locale.ROOT) : "";
    if ("xml".equals(ext) && source != null && !source.isBlank()) return source;
    final String stem = dot > 0 ? file.substring(0, dot) : file;
    return "index".equalsIgnoreCase(stem) && parts.length > 1 ? parts[parts.length - 2] : stem;
  }
}
