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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Fits a job input into its limit, keeping what a reader needs (Ai-router#57).
 *
 * <p>An input within its limit is left as it is. A longer one that is JSON (a forge's list of
 * releases, say) first loses the fields that tell a reader nothing: the lists and links in {@link
 * #NOISE}, every {@code url} and {@code *_url}, nulls, and an account object, which becomes its
 * {@code login}. If that is still too long, its long texts are each shortened to the same length,
 * the longest that fits (a text that its mark would make no shorter is left whole), so every item
 * of a list keeps its name and date and an equal share of its notes. Anything else, and JSON that
 * still doesn't fit, is cut at the limit from the start.
 */
final class InputTrim {

  /** The mark that ends a text cut at the limit. */
  static final String CUT = "\n[cut]";

  /** Object fields dropped from JSON that is over its limit. */
  static final Set<String> NOISE =
      Set.of("assets", "reactions", "node_id", "performed_via_github_app", "url");

  /** A long text is never shortened below this many characters. */
  static final int SHORTEST = 200;

  private static final ObjectMapper JSON = new ObjectMapper();

  /**
   * What fitting gave.
   *
   * @param text the text for the model
   * @param original how long the input was
   * @param cut whether any of its content was left out (dropping the noise fields alone is not)
   */
  record Trimmed(String text, int original, boolean cut) {}

  private InputTrim() {}

  /**
   * Fits a text into a limit.
   *
   * @param raw the input as fetched ({@code null}: empty)
   * @param limit the most characters to keep
   * @return the fitted text
   */
  static Trimmed fit(final String raw, final int limit) {
    final String text = raw == null ? "" : raw.strip();
    if (text.length() <= limit) return new Trimmed(text, text.length(), false);
    final JsonNode tree = parse(text);
    if (tree != null) {
      final JsonNode lean = lean(tree);
      final String whole = lean.toString();
      if (whole.length() <= limit) return new Trimmed(whole, text.length(), false);
      final String shortened = shortened(lean, limit);
      if (shortened != null) return new Trimmed(shortened, text.length(), true);
      return new Trimmed(whole.substring(0, limit) + CUT, text.length(), true);
    }
    return new Trimmed(text.substring(0, limit) + CUT, text.length(), true);
  }

  private static @Nullable JsonNode parse(final String text) {
    final char first = text.charAt(0);
    if (first != '{' && first != '[') return null;
    try {
      return JSON.readTree(text);
    } catch (JsonProcessingException e) {
      return null;
    }
  }

  // A copy without the noise.
  private static JsonNode lean(final JsonNode node) {
    if (node.isArray()) {
      final ArrayNode out = JsonNodeFactory.instance.arrayNode();
      node.forEach(item -> out.add(lean(item)));
      return out;
    }
    if (!node.isObject()) return node;
    if (node.path("login").isTextual()) return node.get("login");
    final ObjectNode out = JsonNodeFactory.instance.objectNode();
    for (final Map.Entry<String, JsonNode> field : node.properties()) {
      final String name = field.getKey();
      if (NOISE.contains(name) || name.endsWith("_url") || field.getValue().isNull()) continue;
      out.set(name, lean(field.getValue()));
    }
    return out;
  }

  // The tree with every text longer than some length shortened to it, for the greatest such
  // length that fits; null when even the shortest doesn't.
  private static @Nullable String shortened(final JsonNode lean, final int limit) {
    int low = SHORTEST;
    int high = longest(lean);
    String best = null;
    while (low <= high) {
      final int mid = (low + high) >>> 1;
      final String tried = capped(lean, mid).toString();
      if (tried.length() <= limit) {
        best = tried;
        low = mid + 1;
      } else {
        high = mid - 1;
      }
    }
    return best;
  }

  private static int longest(final JsonNode node) {
    if (node.isTextual()) return node.textValue().length();
    int most = 0;
    for (final JsonNode child : node) most = Math.max(most, longest(child));
    return most;
  }

  private static JsonNode capped(final JsonNode node, final int most) {
    if (node.isTextual()) {
      // A text is shortened only when that saves room: one barely over the length would grow by
      // its mark, and the search for the length relies on a longer one never making the JSON
      // shorter.
      final String s = node.textValue();
      final String mark = " … [cut " + (s.length() - most) + " characters]";
      return s.length() <= most + mark.length()
          ? node
          : JsonNodeFactory.instance.textNode(s.substring(0, most) + mark);
    }
    if (node.isArray()) {
      final ArrayNode out = JsonNodeFactory.instance.arrayNode();
      node.forEach(item -> out.add(capped(item, most)));
      return out;
    }
    if (!node.isObject()) return node;
    final ObjectNode out = JsonNodeFactory.instance.objectNode();
    node.properties().forEach(f -> out.set(f.getKey(), capped(f.getValue(), most)));
    return out;
  }
}
