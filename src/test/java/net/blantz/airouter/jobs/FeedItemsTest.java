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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.util.concurrent.Futures;
import io.qdrant.client.PointIdFactory;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.ValueFactory;
import io.qdrant.client.grpc.Points.RetrievedPoint;
import io.qdrant.client.grpc.Points.ScrollPoints;
import io.qdrant.client.grpc.Points.ScrollResponse;
import java.time.Instant;
import java.util.List;
import net.blantz.rag.RagContract;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

@DisplayName("FeedItems")
class FeedItemsTest {

  static RetrievedPoint point(final String source, final String text, final String published) {
    final RetrievedPoint.Builder b =
        RetrievedPoint.newBuilder()
            .setId(PointIdFactory.id(1))
            .putPayload(RagContract.SOURCE, ValueFactory.value(source))
            .putPayload(RagContract.TEXT_SEGMENT, ValueFactory.value(text))
            .putPayload(RagContract.LINK, ValueFactory.value("https://x.com/" + source))
            .putPayload(RagContract.CHUNK_INDEX, ValueFactory.value(0));
    if (published != null) b.putPayload(RagContract.PUBLISHED_AT, ValueFactory.value(published));
    return b.build();
  }

  @Test
  @DisplayName("reads the items page by page, oldest first, skipping ones without a good date")
  void since() throws Exception {
    final QdrantClient client = mock(QdrantClient.class);
    final ScrollResponse first =
        ScrollResponse.newBuilder()
            .addResult(point("bbc", "# Later\nSource: bbc", "2026-11-22T12:00:00Z"))
            .addResult(point("npr", "# No date", null))
            .setNextPageOffset(PointIdFactory.id(2))
            .build();
    final ScrollResponse second =
        ScrollResponse.newBuilder()
            .addResult(point("ars", "Plain first line\nmore", "2026-11-22T08:00:00Z"))
            .addResult(point("y", "# Bad date", "yesterday"))
            .build();
    when(client.scrollAsync(any(ScrollPoints.class)))
        .thenReturn(Futures.immediateFuture(first), Futures.immediateFuture(second));
    final List<FeedItems.Item> items =
        new FeedItems(client, "documents_v2").since(Instant.parse("2026-11-21T00:00:00Z"));
    assertEquals(
        List.of("Plain first line", "Later"), items.stream().map(FeedItems.Item::title).toList());
    assertEquals("https://x.com/bbc", items.get(1).link());
    assertEquals("", items.get(1).summary());
    final ArgumentCaptor<ScrollPoints> requests = ArgumentCaptor.forClass(ScrollPoints.class);
    verify(client, times(2)).scrollAsync(requests.capture());
    assertEquals(PointIdFactory.id(2), requests.getAllValues().get(1).getOffset());
    assertEquals("documents_v2", requests.getAllValues().get(0).getCollectionName());
  }

  @Test
  @DisplayName("reading stops once the most items a run takes are read, whatever is left")
  void readingStopsAtTheMostItemsARunTakes() throws Exception {
    final ScrollResponse.Builder page =
        ScrollResponse.newBuilder().setNextPageOffset(PointIdFactory.id(9));
    for (int i = 0; i < FeedItems.MAX_ITEMS; i++) {
      page.addResult(point("s" + i, "# t", "2026-11-22T12:00:00Z"));
    }
    final QdrantClient client = mock(QdrantClient.class);
    when(client.scrollAsync(any(ScrollPoints.class)))
        .thenReturn(Futures.immediateFuture(page.build()));
    assertEquals(
        FeedItems.MAX_ITEMS,
        new FeedItems(client, "d").since(Instant.parse("2026-11-21T00:00:00Z")).size());
    // The page said there was more; exactly the maximum is already enough not to ask for it.
    verify(client, times(1)).scrollAsync(any(ScrollPoints.class));
  }

  @Test
  @DisplayName("titles: the heading's text, else the first line, cut at 200 characters")
  void titles() {
    assertEquals("Title", FeedItems.title("## Title\nbody"));
    assertEquals("", FeedItems.title("  "));
    assertEquals("x".repeat(200), FeedItems.title("x".repeat(200)));
    assertEquals("x".repeat(200) + " …", FeedItems.title("x".repeat(201)));
    assertEquals("x".repeat(200) + " …", FeedItems.title("x".repeat(250)));
    assertNull(
        FeedItems.item(
            RetrievedPoint.newBuilder()
                .putPayload(RagContract.PUBLISHED_AT, ValueFactory.value(3))
                .build()));
  }
}
