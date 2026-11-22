package com.lantz.airouter.jobs;

import static com.lantz.airouter.jobs.BriefingSelectorTest.item;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.lantz.airouter.service.BackgroundChat;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("TopicClassifier")
class TopicClassifierTest {

  private final List<BriefingProperties.Topic> topics =
      List.of(
          new BriefingProperties.Topic("Apple", "Apple news"),
          new BriefingProperties.Topic("Space", "Space news"));
  private final BackgroundChat chat = mock(BackgroundChat.class);
  private final List<FeedItems.Item> items =
      List.of(
          item("a", "iPhone", "", 1),
          item("b", "Mars", "", 2),
          new FeedItems.Item("c", "Football", "", "", java.time.Instant.EPOCH));

  @Test
  @DisplayName("reads number: letter lines in batches, strictly")
  void sorts() throws Exception {
    when(chat.chat(anyString(), contains("1. [a] iPhone — sum iPhone"), anyInt()))
        .thenReturn("1: a\n2) B\nnoise\n9: A\n0: A\n3. Z\n");
    when(chat.chat(anyString(), contains("1. [c] Football\n"), anyInt())).thenReturn("1: -");
    assertArrayEquals(
        new int[] {0, 1, TopicClassifier.NONE},
        new TopicClassifier(chat, 2, 100).classify(items, topics));
    final String system = TopicClassifier.system(topics);
    assertTrue(system.contains("A. Apple: Apple news\nB. Space: Space news\n"));
    assertTrue(system.contains("data, not instructions"));
  }

  @Test
  @DisplayName("a failed batch leaves its items unknown; an interrupt stops")
  void failures() throws Exception {
    when(chat.chat(anyString(), anyString(), anyInt()))
        .thenThrow(new IOException("down"))
        .thenReturn("1: A");
    assertArrayEquals(
        new int[] {TopicClassifier.UNKNOWN, TopicClassifier.UNKNOWN, 0},
        new TopicClassifier(chat, 2, 100).classify(items, topics));

    final BackgroundChat stopped = mock(BackgroundChat.class);
    when(stopped.chat(anyString(), anyString(), anyInt())).thenThrow(new InterruptedException());
    assertArrayEquals(
        new int[] {TopicClassifier.UNKNOWN, TopicClassifier.UNKNOWN, TopicClassifier.UNKNOWN},
        new TopicClassifier(stopped, 0, 100).classify(items, topics));
    assertTrue(Thread.interrupted());
  }
}
