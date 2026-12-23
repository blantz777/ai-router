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

import java.time.Instant;
import java.util.List;
import java.util.Set;
import net.blantz.airouter.jobs.BriefingSelector.Section;
import net.blantz.airouter.jobs.FeedItems.Item;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("BriefingSelector")
class BriefingSelectorTest {

  static Item item(final String source, final String title, final String link, final int minute) {
    return new Item(
        source,
        title,
        link,
        "sum " + title,
        Instant.parse("2026-11-22T10:00:00Z").plusSeconds(60L * minute));
  }

  private final List<String> topics = List.of("Apple", "Space");

  private static List<String> leads(final Section s) {
    return s.stories().stream().map(st -> st.lead().title()).toList();
  }

  private static final float[] X = {1, 0};
  private static final float[] Y = {0, 1};

  /**
   * The stories made of items all in one topic, as {@code lead:others} by source ({@code a:b,c} is
   * a's item leading a story b and c also tell).
   */
  private static List<String> stories(
      final double sameStory, final List<Item> items, final List<float[]> vectors) {
    final List<Section> sections =
        new BriefingSelector(sameStory, 9)
            .select(items, new int[items.size()], vectors, List.of("T"), Set.of(), Set.of());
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
  @DisplayName("groups by topic; folds a story by vector, link or title; more sources first")
  void selects() {
    final List<Item> items =
        List.of(
            item("macrumors", "iPhone 18", "https://macrumors.com/a", 1),
            item("9to5mac", "Apple's iPhone 18 is here", "https://9to5mac.com/a", 2),
            item("9to5mac", "Apple's iPhone 18 is here", "https://9to5mac.com/a2", 3),
            item("appleinsider", "iPhone 18", "https://appleinsider.com/x", 0),
            item("macrumors", "Mac Pro", "https://macrumors.com/m", 9),
            item("ars", "Mac Pro", "https://macrumors.com/m", 8),
            item("ars", "Mars", "https://ars.com/m", 5),
            item("bbc", "Football", "https://bbc.com/f", 6),
            item("bbc", "Odd", "https://bbc.com/o", 7));
    // The last two have no topic: one the model gave none, one an index just past the last topic.
    final int[] topicOf = {0, 0, 0, 0, 0, 0, 1, TopicClassifier.NONE, topics.size()};
    final List<float[]> v =
        List.of(
            new float[] {1, 0},
            new float[] {0.99f, 0.1f},
            new float[] {0.99f, 0.1f},
            new float[] {-1, 0},
            new float[] {0, 1},
            new float[] {1, 1},
            new float[] {0, 1},
            new float[] {1, 0},
            new float[] {1, 0});
    final List<Section> sections =
        new BriefingSelector(0.95, 6).select(items, topicOf, v, topics, Set.of(), Set.of());
    assertEquals(2, sections.size());
    final Section apple = sections.get(0);
    // The iPhone story: 9to5mac's newest copy leads, its repeat is dropped, macrumors joins by
    // vector and appleinsider by title; ars's copy of the Mac Pro link is dropped.
    assertEquals(List.of("Apple's iPhone 18 is here", "Mac Pro"), leads(apple));
    assertEquals(
        List.of("macrumors", "appleinsider"),
        apple.stories().get(0).others().stream().map(Item::source).toList());
    assertEquals(List.of(), apple.stories().get(1).others());
    assertEquals(List.of("Mars"), leads(sections.get(1)));
  }

  @Test
  @DisplayName("sources, exclusions and the per-topic cap apply")
  void filters() {
    final List<Item> items =
        List.of(item("a", "one", "", 3), item("b", "two", "", 2), item("c", "three", "", 1));
    final int[] topicOf = {0, 0, 0};
    final List<float[]> v = List.of(new float[] {1, 0}, new float[] {0, 1}, new float[] {1, 1});
    assertEquals(
        List.of("one"),
        leads(
            new BriefingSelector(0.99, 1)
                .select(items, topicOf, v, topics, Set.of(), Set.of())
                .get(0)));
    assertEquals(
        List.of("two"),
        leads(
            new BriefingSelector(0.99, 5)
                .select(items, topicOf, v, topics, Set.of("b", "c"), Set.of("c"))
                .get(0)));
  }

  @Test
  @DisplayName("an item as close to its story as the setting asks, and no closer, joins it")
  void anItemExactlyAsCloseAsTheSettingAsksJoinsTheStory() {
    assertEquals(
        List.of("a:b"),
        stories(1.0, List.of(item("a", "A", "", 2), item("b", "B", "", 1)), List.of(X, X)));
  }

  @Test
  @DisplayName("an item close to two stories joins the newer one only")
  void anItemCloseToTwoStoriesJoinsTheNewerOne() {
    final float[] both = {1, 1};
    assertEquals(
        List.of("a:c", "b:"),
        stories(
            0.7,
            List.of(item("a", "A", "", 3), item("b", "B", "", 2), item("c", "C", "", 1)),
            List.of(X, Y, both)));
  }

  @Test
  @DisplayName("an item that is like nothing in a story with several sources starts its own")
  void anUnrelatedItemDoesNotJoinAStoryThatHasOthers() {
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
  @DisplayName("the lead's title, whatever its case and spacing, folds another source's item in")
  void theLeadsTitleFoldsAnotherSourcesItemIn() {
    assertEquals(
        List.of("a:b"),
        stories(
            0.9,
            List.of(
                item("a", "Big News", "https://l/1", 2), item("b", " big news ", "https://l/2", 1)),
            List.of(X, Y)));
  }

  @Test
  @DisplayName("blank titles are not the same title")
  void blankTitlesAreNotTheSameTitle() {
    assertEquals(
        List.of("a:", "b:"),
        stories(
            0.9,
            List.of(item("a", " ", "https://l/1", 2), item("b", " ", "https://l/2", 1)),
            List.of(X, Y)));
  }

  @Test
  @DisplayName("a link the story already has, its lead's or another item's, is not listed twice")
  void aLinkTheStoryAlreadyHasIsNotListedTwice() {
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
  @DisplayName("items without links are not the same article for that")
  void itemsWithoutLinksAreNotRepeatsOfEachOther() {
    assertEquals(
        List.of("a:b"),
        stories(0.9, List.of(item("a", "One", "", 2), item("b", "Two", "", 1)), List.of(X, X)));
  }

  @Test
  @DisplayName("only the same title from the same source is dropped as a repeat")
  void onlyTheSameTitleFromTheSameSourceIsARepeat() {
    // The same source under another title is a second article on the story.
    assertEquals(
        List.of("a:a"),
        stories(
            0.9,
            List.of(item("a", "One", "https://l/1", 2), item("a", "Two", "https://l/2", 1)),
            List.of(X, X)));
    // The same title from another source is that source telling it too.
    assertEquals(
        List.of("a:b"),
        stories(
            0.9,
            List.of(item("a", "One", "https://l/1", 2), item("b", "One", "https://l/2", 1)),
            List.of(X, X)));
  }

  @Test
  @DisplayName("cosine is 0 for empty, zero or mismatched vectors")
  void cosine() {
    assertEquals(1.0, BriefingSelector.cosine(new float[] {2, 0}, new float[] {3, 0}), 1e-9);
    assertEquals(0.0, BriefingSelector.cosine(new float[] {}, new float[] {}));
    assertEquals(0.0, BriefingSelector.cosine(new float[] {1}, new float[] {1, 0}));
    assertEquals(0.0, BriefingSelector.cosine(new float[] {0, 0}, new float[] {1, 0}));
    assertEquals(0.0, BriefingSelector.cosine(new float[] {1, 0}, new float[] {0, 0}));
  }
}
