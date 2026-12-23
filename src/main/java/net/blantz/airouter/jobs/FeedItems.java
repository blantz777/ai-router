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
package net.blantz.airouter.jobs;

import com.google.protobuf.Timestamp;
import io.qdrant.client.ConditionFactory;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.WithPayloadSelectorFactory;
import io.qdrant.client.grpc.Common.DatetimeRange;
import io.qdrant.client.grpc.Common.Filter;
import io.qdrant.client.grpc.JsonWithInt.Value;
import io.qdrant.client.grpc.Points.RetrievedPoint;
import io.qdrant.client.grpc.Points.ScrollPoints;
import io.qdrant.client.grpc.Points.ScrollResponse;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import net.blantz.rag.RagContract;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/**
 * The RSS items ingest-watcher wrote to {@code documents_v2} since a time (ingest-watcher#2): one
 * per item, from its first chunk.
 */
@Component
public class FeedItems {

  /** Points read per scroll page. */
  static final int PAGE = 256;

  /** Items read at most per run, so a long gap can't flood the briefing. */
  static final int MAX_ITEMS = 5000;

  /**
   * One feed item.
   *
   * @param source its feed (staging folder)
   * @param title its title
   * @param link its article URL ({@code ""} when the feed gave none)
   * @param summary Apple's one-sentence summary ({@code ""} when there is none)
   * @param publishedAt when it was published
   */
  public record Item(
      String source, String title, String link, String summary, Instant publishedAt) {}

  private final QdrantClient client;
  private final String collection;

  /**
   * Creates the reader.
   *
   * @param client the shared Qdrant client
   * @param collection the RAG collection ({@code qdrant.collection})
   */
  public FeedItems(
      final QdrantClient client,
      @org.springframework.beans.factory.annotation.Value("${qdrant.collection:documents}")
          final String collection) {
    this.client = client;
    this.collection = collection;
  }

  /**
   * The items published since a time, oldest first.
   *
   * @param since the earliest publish time
   * @return the items (at most {@link #MAX_ITEMS})
   * @throws ExecutionException if Qdrant fails
   * @throws InterruptedException if interrupted
   */
  public List<Item> since(final Instant since) throws ExecutionException, InterruptedException {
    final Filter filter =
        Filter.newBuilder()
            .addMust(
                ConditionFactory.datetimeRange(
                    RagContract.PUBLISHED_AT,
                    DatetimeRange.newBuilder()
                        .setGte(
                            Timestamp.newBuilder()
                                .setSeconds(since.getEpochSecond())
                                .setNanos(since.getNano()))
                        .build()))
            .addMust(ConditionFactory.match(RagContract.CHUNK_INDEX, 0L))
            .build();
    final List<Item> items = new ArrayList<>();
    final ScrollPoints.Builder request =
        ScrollPoints.newBuilder()
            .setCollectionName(collection)
            .setFilter(filter)
            .setLimit(PAGE)
            .setWithPayload(WithPayloadSelectorFactory.enable(true));
    while (true) {
      final ScrollResponse page = client.scrollAsync(request.build()).get();
      for (final RetrievedPoint p : page.getResultList()) {
        final Item item = item(p);
        if (item != null) items.add(item);
      }
      if (!page.hasNextPageOffset() || items.size() >= MAX_ITEMS) break;
      request.setOffset(page.getNextPageOffset());
    }
    items.sort(java.util.Comparator.comparing(Item::publishedAt));
    return items;
  }

  /** The item a first chunk is, or {@code null} when it has no publish time. */
  static @Nullable Item item(final RetrievedPoint p) {
    final Map<String, Value> payload = p.getPayloadMap();
    final Instant published = instant(text(payload, RagContract.PUBLISHED_AT));
    if (published == null) return null;
    return new Item(
        text(payload, RagContract.SOURCE),
        title(text(payload, RagContract.TEXT_SEGMENT)),
        text(payload, RagContract.LINK),
        text(payload, RagContract.SUMMARY),
        published);
  }

  /** The item's title: the first line of its document ({@code # Title}), else its first words. */
  static String title(final String text) {
    final String first = text.strip().lines().findFirst().orElse("").strip();
    final String title = first.startsWith("#") ? first.replaceFirst("^#+\\s*", "") : first;
    return title.length() > 200 ? title.substring(0, 200).strip() + " …" : title;
  }

  private static String text(final Map<String, Value> payload, final String key) {
    final Value v = payload.get(key);
    return v == null || !v.hasStringValue() ? "" : v.getStringValue();
  }

  private static @Nullable Instant instant(final String text) {
    if (text.isBlank()) return null;
    try {
      return Instant.parse(text);
    } catch (DateTimeParseException e) {
      return null;
    }
  }
}
