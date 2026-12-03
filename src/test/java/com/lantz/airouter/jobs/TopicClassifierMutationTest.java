package com.lantz.airouter.jobs;

import static com.lantz.airouter.jobs.BriefingSelectorTest.item;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lantz.airouter.service.BackgroundChat;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("TopicClassifier (edges)")
class TopicClassifierMutationTest {

  private static final int U = TopicClassifier.UNKNOWN;

  @Test
  @DisplayName("a full last batch is not followed by an empty one")
  void fullBatches() throws Exception {
    final BackgroundChat chat = mock(BackgroundChat.class);
    when(chat.chat(anyString(), anyString(), anyInt())).thenReturn("1: A\n2: B");
    final List<BriefingProperties.Topic> topics =
        List.of(
            new BriefingProperties.Topic("Apple", "Apple news"),
            new BriefingProperties.Topic("Space", "Space news"));
    assertArrayEquals(
        new int[] {0, 1},
        new TopicClassifier(chat, 2, 10)
            .classify(List.of(item("a", "x", "", 1), item("b", "y", "", 2)), topics));
    verify(chat, times(1)).chat(anyString(), anyString(), anyInt());
  }

  @Test
  @DisplayName("parse skips noise and keeps going")
  void noise() {
    final int[] out = {U, U};
    TopicClassifier.parse("noise\n1: A\n2: B", out, 0, 2, 2);
    assertArrayEquals(new int[] {0, 1}, out);
  }

  @Test
  @DisplayName("parse ignores numbers outside the batch")
  void outside() {
    final int[] out = {U, U, U, U};
    TopicClassifier.parse("0: A\n1: B\n2: A\n3: A", out, 1, 2, 2);
    assertArrayEquals(new int[] {U, 1, 0, U}, out);
  }

  @Test
  @DisplayName("parse ignores a letter past the last topic")
  void pastLastTopic() {
    final int[] out = {U, U};
    TopicClassifier.parse("1: C\n2: Z", out, 0, 2, 2);
    assertArrayEquals(new int[] {U, U}, out);
  }
}
