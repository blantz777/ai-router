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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import net.blantz.airouter.jobs.FeedItems.Item;

/**
 * Turns the sorted items into a briefing's sections, without a model: per topic, items about the
 * same story (an embedding of title and summary this similar, the same link or the same title) are
 * folded into one story with every source's link; stories told by more sources come first, then the
 * newest; each topic keeps its best {@code perTopic}.
 */
final class BriefingSelector {

  /**
   * A story: its newest item and the same story from other items.
   *
   * @param lead the newest item
   * @param others the same story from other items, newest first
   */
  record Story(Item lead, List<Item> others) {}

  /**
   * One topic's stories.
   *
   * @param topic the heading
   * @param stories best first
   */
  record Section(String topic, List<Story> stories) {}

  private final double sameStory;
  private final int perTopic;

  BriefingSelector(final double sameStory, final int perTopic) {
    this.sameStory = sameStory;
    this.perTopic = perTopic;
  }

  /**
   * Builds the sections.
   *
   * @param items the feed items
   * @param topicOf each item's topic index (anything else, such as {@link TopicClassifier#NONE},
   *     leaves it out)
   * @param vectors each item's embedding (title and summary)
   * @param topics the topic names, in order
   * @param sources only these sources (empty: all)
   * @param excluded sources left out
   * @return one section per topic that has a story, in topic order
   */
  List<Section> select(
      final List<Item> items,
      final int[] topicOf,
      final List<float[]> vectors,
      final List<String> topics,
      final Set<String> sources,
      final Set<String> excluded) {
    final List<List<Integer>> byTopic = new ArrayList<>();
    topics.forEach(t -> byTopic.add(new ArrayList<>()));
    for (int i = 0; i < items.size(); i++) {
      final Item item = items.get(i);
      final int t = topicOf[i];
      if (t < 0
          || t >= topics.size()
          || excluded.contains(item.source())
          || (!sources.isEmpty() && !sources.contains(item.source()))) {
        continue;
      }
      byTopic.get(t).add(i);
    }
    final List<Section> sections = new ArrayList<>();
    for (int t = 0; t < topics.size(); t++) {
      final List<Story> stories = stories(byTopic.get(t), items, vectors);
      if (!stories.isEmpty()) sections.add(new Section(topics.get(t), stories));
    }
    return sections;
  }

  /** Folds one topic's items into stories, best first, at most {@code perTopic}. */
  private List<Story> stories(
      final List<Integer> indexes, final List<Item> items, final List<float[]> vectors) {
    indexes.sort(Comparator.comparing((Integer i) -> items.get(i).publishedAt()).reversed());
    final List<Integer> leads = new ArrayList<>();
    final List<List<Item>> others = new ArrayList<>();
    for (final int i : indexes) {
      int same = -1;
      for (int k = 0; k < leads.size() && same < 0; k++) {
        final int lead = leads.get(k);
        if (sameStory(items.get(i), items.get(lead), others.get(k))
            || cosine(vectors.get(i), vectors.get(lead)) >= sameStory) {
          same = k;
        }
      }
      if (same < 0) {
        leads.add(i);
        others.add(new ArrayList<>());
      } else if (!repeat(items.get(i), items.get(leads.get(same)), others.get(same))) {
        others.get(same).add(items.get(i));
      }
    }
    final List<Story> stories = new ArrayList<>();
    for (int k = 0; k < leads.size(); k++) {
      stories.add(new Story(items.get(leads.get(k)), List.copyOf(others.get(k))));
    }
    // More sources first; among equals, the order above (newest first) stays.
    stories.sort(Comparator.comparingInt((Story s) -> s.others().size()).reversed());
    return stories.subList(0, Math.min(perTopic, stories.size()));
  }

  /** The same link or the same title as the story's lead or another of its items. */
  private static boolean sameStory(final Item item, final Item lead, final List<Item> others) {
    return repeat(item, lead, others)
        || same(item.title(), lead.title())
        || others.stream().anyMatch(o -> same(item.title(), o.title()));
  }

  /** The same article seen twice (a feed listing it under two ids, or twice in a feed). */
  private static boolean repeat(final Item item, final Item lead, final List<Item> others) {
    if (same(item.title(), lead.title()) && item.source().equals(lead.source())) return true;
    if (item.link().isBlank()) return false;
    return item.link().equals(lead.link())
        || others.stream().anyMatch(o -> item.link().equals(o.link()));
  }

  private static boolean same(final String a, final String b) {
    return !a.isBlank()
        && a.strip().toLowerCase(Locale.ROOT).equals(b.strip().toLowerCase(Locale.ROOT));
  }

  /**
   * Cosine similarity.
   *
   * @param a a vector
   * @param b another, of the same length
   * @return the similarity, 0 for a zero or mismatched vector
   */
  @SuppressWarnings("PMD.UseVarargs") // two vectors, not a list of values
  static double cosine(final float[] a, final float[] b) {
    if (a.length != b.length || a.length == 0) return 0;
    double dot = 0;
    double na = 0;
    double nb = 0;
    for (int i = 0; i < a.length; i++) {
      dot += a[i] * b[i];
      na += a[i] * a[i];
      nb += b[i] * b[i];
    }
    return na == 0 || nb == 0 ? 0 : dot / Math.sqrt(na * nb);
  }
}
