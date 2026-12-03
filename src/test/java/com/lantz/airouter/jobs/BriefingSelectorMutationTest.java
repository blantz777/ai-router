package com.lantz.airouter.jobs;

import static com.lantz.airouter.jobs.BriefingSelectorTest.item;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.lantz.airouter.jobs.BriefingSelector.Section;
import com.lantz.airouter.jobs.FeedItems.Item;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("BriefingSelector (edges)")
class BriefingSelectorMutationTest {

  private static final float[] X = {1, 0};
  private static final float[] Y = {0, 1};

  /** The leads of the one section, each with its others' sources after a colon. */
  private static List<String> stories(
      final double same, final List<Item> items, final List<float[]> v) {
    final int[] topicOf = new int[items.size()];
    final List<Section> sections =
        new BriefingSelector(same, 9).select(items, topicOf, v, List.of("T"), Set.of(), Set.of());
    if (sections.isEmpty()) return List.of();
    return sections.get(0).stories().stream()
        .map(
            s ->
                s.lead().source()
                    + ":"
                    + String.join(",", s.others().stream().map(Item::source).toList()))
        .toList();
  }

  @Test
  @DisplayName("a topic index equal to the number of topics is left out")
  void topicPastEnd() {
    final List<Section> sections =
        new BriefingSelector(0.9, 6)
            .select(
                List.of(item("a", "x", "", 1)),
                new int[] {1},
                List.of(X),
                List.of("T"),
                Set.of(),
                Set.of());
    assertEquals(List.of(), sections);
  }

  @Test
  @DisplayName("an item close to two stories joins the first one")
  void firstMatch() {
    final float[] both = {1, 1};
    assertEquals(
        List.of("a:c", "b:"),
        stories(
            0.7,
            List.of(item("a", "A", "", 3), item("b", "B", "", 2), item("c", "C", "", 1)),
            List.of(X, Y, both)));
  }

  @Test
  @DisplayName("a similarity exactly at the threshold is the same story")
  void exactThreshold() {
    assertEquals(
        List.of("a:b"),
        stories(1.0, List.of(item("a", "A", "", 2), item("b", "B", "", 1)), List.of(X, X)));
  }

  @Test
  @DisplayName("the lead's link folds and drops an item; so does an other's link")
  void sameLink() {
    assertEquals(
        List.of("a:"),
        stories(
            0.9,
            List.of(item("a", "A", "https://l/1", 2), item("b", "B", "https://l/1", 1)),
            List.of(X, Y)));
    assertEquals(
        List.of("a:b"),
        stories(
            0.9,
            List.of(
                item("a", "A", "https://l/1", 3),
                item("b", "B", "https://l/2", 2),
                item("c", "C", "https://l/2", 1)),
            List.of(X, X, Y)));
  }

  @Test
  @DisplayName("the lead's title folds an item from another source")
  void sameTitle() {
    assertEquals(
        List.of("a:b"),
        stories(
            0.9,
            List.of(
                item("a", "Big News", "https://l/1", 2), item("b", " big news ", "https://l/2", 1)),
            List.of(X, Y)));
  }

  @Test
  @DisplayName("an unrelated item doesn't join a story that has others")
  void unrelated() {
    assertEquals(
        List.of("a:b", "c:"),
        stories(
            0.9,
            List.of(
                item("a", "A", "https://l/1", 3),
                item("b", "B", "https://l/2", 2),
                item("c", "C", "https://l/3", 1)),
            List.of(X, X, Y)));
  }

  @Test
  @DisplayName("a repeat needs both the same title and the same source")
  void repeatNeedsBoth() {
    // Same source, other title: joins.
    assertEquals(
        List.of("a:a"),
        stories(
            0.9,
            List.of(item("a", "One", "https://l/1", 2), item("a", "Two", "https://l/2", 1)),
            List.of(X, X)));
    // Same title, other source: joins.
    assertEquals(
        List.of("a:b"),
        stories(
            0.9,
            List.of(item("a", "One", "https://l/1", 2), item("b", "One", "https://l/2", 1)),
            List.of(X, X)));
  }

  @Test
  @DisplayName("items without links are not repeats of each other")
  void blankLinks() {
    assertEquals(
        List.of("a:b"),
        stories(0.9, List.of(item("a", "One", "", 2), item("b", "Two", "", 1)), List.of(X, X)));
  }

  @Test
  @DisplayName("blank titles are not the same title")
  void blankTitles() {
    assertEquals(
        List.of("a:", "b:"),
        stories(
            0.9,
            List.of(item("a", " ", "https://l/1", 2), item("b", " ", "https://l/2", 1)),
            List.of(X, Y)));
  }
}
