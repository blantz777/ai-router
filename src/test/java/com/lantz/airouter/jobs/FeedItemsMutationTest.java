package com.lantz.airouter.jobs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.util.concurrent.Futures;
import io.qdrant.client.PointIdFactory;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Points.ScrollPoints;
import io.qdrant.client.grpc.Points.ScrollResponse;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("FeedItems (edges)")
class FeedItemsMutationTest {

  @Test
  @DisplayName("reading stops at exactly the maximum even when there are more pages")
  void stopsAtMax() throws Exception {
    final ScrollResponse.Builder page =
        ScrollResponse.newBuilder().setNextPageOffset(PointIdFactory.id(9));
    for (int i = 0; i < FeedItems.MAX_ITEMS; i++) {
      page.addResult(FeedItemsTest.point("s" + i, "# t", "2026-11-22T12:00:00Z"));
    }
    final QdrantClient client = mock(QdrantClient.class);
    when(client.scrollAsync(any(ScrollPoints.class)))
        .thenReturn(Futures.immediateFuture(page.build()));
    assertEquals(
        FeedItems.MAX_ITEMS,
        new FeedItems(client, "d").since(Instant.parse("2026-11-21T00:00:00Z")).size());
    verify(client, times(1)).scrollAsync(any(ScrollPoints.class));
  }

  @Test
  @DisplayName("a title of exactly 200 characters is kept whole")
  void exactTitle() {
    assertEquals("x".repeat(200), FeedItems.title("x".repeat(200)));
  }
}
