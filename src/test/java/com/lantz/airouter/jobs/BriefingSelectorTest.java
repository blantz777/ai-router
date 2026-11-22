package com.lantz.airouter.jobs;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.lantz.airouter.jobs.BriefingSelector.Section;
import com.lantz.airouter.jobs.FeedItems.Item;
import java.time.Instant;
import java.util.List;
import java.util.Set;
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
    final int[] topicOf = {0, 0, 0, 0, 0, 0, 1, TopicClassifier.NONE, 7};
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
  @DisplayName("cosine is 0 for empty, zero or mismatched vectors")
  void cosine() {
    assertEquals(1.0, BriefingSelector.cosine(new float[] {2, 0}, new float[] {3, 0}), 1e-9);
    assertEquals(0.0, BriefingSelector.cosine(new float[] {}, new float[] {}));
    assertEquals(0.0, BriefingSelector.cosine(new float[] {1}, new float[] {1, 0}));
    assertEquals(0.0, BriefingSelector.cosine(new float[] {0, 0}, new float[] {1, 0}));
    assertEquals(0.0, BriefingSelector.cosine(new float[] {1, 0}, new float[] {0, 0}));
  }
}
