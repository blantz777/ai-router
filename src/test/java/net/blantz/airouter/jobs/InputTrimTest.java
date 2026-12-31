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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import net.blantz.airouter.jobs.InputTrim.Trimmed;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("InputTrim: a job input fitted into its limit (Ai-router#57)")
class InputTrimTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  @Test
  @DisplayName("an input within its limit is left as it is, noise and all; null is empty")
  void withinTheLimit() {
    final String json = "{\"url\":\"u\",\"assets\":[1],\"a\":null}";
    assertEquals(new Trimmed(json, json.length(), false), InputTrim.fit("  " + json + "\n", 100));
    assertEquals(new Trimmed(json, json.length(), false), InputTrim.fit(json, json.length()));
    assertEquals(new Trimmed("", 0, false), InputTrim.fit(null, 10));
    assertEquals(new Trimmed("", 0, false), InputTrim.fit("   ", 10));
  }

  @Test
  @DisplayName("text that isn't JSON is cut at the limit, and so is broken JSON")
  void plainTextIsCut() {
    assertEquals(new Trimmed("abcde\n[cut]", 6, true), InputTrim.fit("abcdef", 5));
    assertEquals(new Trimmed("<rss>\n[cut]", 11, true), InputTrim.fit("<rss>abcdef", 5));
    assertEquals(new Trimmed("{\"a\":\n[cut]", 9, true), InputTrim.fit("{\"a\": xyz", 5));
    assertEquals(new Trimmed("[1, 2\n[cut]", 9, true), InputTrim.fit("[1, 2, 3,", 5));
  }

  @Test
  @DisplayName("over the limit, JSON loses its noise; when that is enough nothing counts as cut")
  void noiseIsDropped() throws Exception {
    final String raw =
        "[{\"tag_name\":\"v1\",\"url\":\"https://x/1\",\"html_url\":\"https://x/h\","
            + "\"node_id\":\"N\",\"author\":{\"login\":\"ann\",\"id\":7,\"avatar_url\":\"a\"},"
            + "\"assets\":[{\"name\":\""
            + "z".repeat(400)
            + "\"}],\"reactions\":{\"total\":3},\"performed_via_github_app\":{\"x\":1},"
            + "\"closed_at\":null,\"draft\":false,\"count\":2,\"body\":\"notes\","
            + "\"curl\":\"kept\",\"nested\":{\"url\":\"gone\",\"keep\":[{\"x_url\":\"gone\",\"k\":1}]}}]";
    final Trimmed t = InputTrim.fit(raw, 300);
    assertFalse(t.cut());
    assertEquals(raw.length(), t.original());
    assertEquals(
        "[{\"tag_name\":\"v1\",\"author\":\"ann\",\"draft\":false,\"count\":2,\"body\":\"notes\","
            + "\"curl\":\"kept\",\"nested\":{\"keep\":[{\"k\":1}]}}]",
        t.text());
  }

  @Test
  @DisplayName("an object whose login is not text is kept as an object")
  void loginThatIsNotText() {
    final String raw = "{\"user\":{\"login\":5,\"pad\":\"" + "p".repeat(50) + "\"},\"url\":\"u\"}";
    assertEquals(
        "{\"user\":{\"login\":5,\"pad\":\"" + "p".repeat(50) + "\"}}",
        InputTrim.fit(raw, raw.length() - 1).text());
  }

  @Test
  @DisplayName("still too long, every long text is shortened to the same, longest length that fits")
  void longTextsShareTheRoom() throws Exception {
    final StringBuilder raw = new StringBuilder("[");
    for (int i = 1; i <= 4; i++) {
      raw.append(i == 1 ? "" : ",")
          .append("{\"tag_name\":\"v")
          .append(i)
          .append("\",\"body\":\"")
          .append(String.valueOf(i).repeat(i == 4 ? 250 : 5_000))
          .append("\"}");
    }
    final Trimmed t = InputTrim.fit(raw.append(']').toString(), 4_000);
    assertTrue(t.cut());
    assertEquals(raw.length(), t.original());
    assertTrue(t.text().length() <= 4_000, "fits");
    final JsonNode list = JSON.readTree(t.text());
    assertEquals(4, list.size());
    final String first = list.get(0).get("body").asText();
    final int kept = first.indexOf(" … [cut ");
    assertTrue(kept > 1_000, "an equal share, not the shortest: " + kept);
    assertEquals("1".repeat(kept) + " … [cut " + (5_000 - kept) + " characters]", first);
    for (int i = 1; i < 3; i++) {
      assertEquals("v" + (i + 1), list.get(i).get("tag_name").asText());
      assertEquals(first.length(), list.get(i).get("body").asText().length());
    }
    // A text within the shared length is whole.
    assertEquals("4".repeat(250), list.get(3).get("body").asText());
    // One character more for each of the three long texts would not have fitted.
    assertTrue(t.text().length() > 4_000 - 6, "the longest that fits: " + t.text().length());
  }

  @Test
  @DisplayName("a text is never shortened below 200 characters; then the JSON is cut at the limit")
  void shortestThenCut() {
    final String raw = "{\"a\":\"" + "x".repeat(600) + "\",\"b\":\"" + "y".repeat(600) + "\"}";
    // Two texts of 200 and their marks need about 470.
    final Trimmed fits = InputTrim.fit(raw, 480);
    assertTrue(fits.cut());
    assertTrue(fits.text().startsWith("{\"a\":\"" + "x".repeat(200)));
    assertTrue(fits.text().endsWith("characters]\"}"));
    final Trimmed tooSmall = InputTrim.fit(raw, 300);
    assertTrue(tooSmall.cut());
    assertEquals(raw.substring(0, 300) + "\n[cut]", tooSmall.text());
    assertEquals(raw.length(), tooSmall.original());
  }

  @Test
  @DisplayName("numbers and flags too long for the limit are cut as text; exact fit is not cut")
  void noLongTexts() {
    final StringBuilder raw = new StringBuilder("[");
    for (int i = 0; i < 100; i++) raw.append(i == 0 ? "" : ",").append(123_456);
    final String list = raw.append(']').toString();
    assertEquals(list.substring(0, 50) + "\n[cut]", InputTrim.fit(list, 50).text());
    // Shortening to exactly the limit counts as fitting.
    final String two = "{\"a\":\"" + "x".repeat(300) + "\"}";
    final String shortened = InputTrim.fit(two, two.length() - 1).text();
    assertTrue(shortened.length() <= two.length() - 1);
    assertTrue(shortened.contains(" … [cut "));
  }

  private static String mixed(final int a, final int b, final int z) {
    return "{\"n\":7,\"ok\":true,\"a\":\""
        + text('x', 1_000, a)
        + "\",\"b\":\""
        + text('y', 250, b)
        + "\",\"list\":[1.5,\""
        + text('z', 1_000, z)
        + "\"]}";
  }

  // A text of `length` characters, shortened to `kept` when it is longer.
  private static String text(final char c, final int length, final int kept) {
    final String mark = " … [cut " + (length - kept) + " characters]";
    return length <= kept + mark.length()
        ? String.valueOf(c).repeat(length)
        : String.valueOf(c).repeat(kept) + mark;
  }

  @Test
  @DisplayName("at every limit the shared length is exactly the longest that fits")
  void theSharedLengthIsTheLongestThatFits() {
    final String raw = mixed(1_000, 1_000, 1_000);
    final int least = mixed(200, 200, 200).length();
    for (int limit = least; limit < raw.length(); limit++) {
      String expected = null;
      for (int kept = 1_000; kept >= 200 && expected == null; kept--) {
        final String tried = mixed(kept, kept, kept);
        if (tried.length() <= limit) expected = tried;
      }
      final Trimmed t = InputTrim.fit(raw, limit);
      assertEquals(expected, t.text(), "limit " + limit);
      assertTrue(t.cut());
    }
    // One character under what the shortest needs: nothing fits, so it is cut as text.
    assertEquals(raw.substring(0, least - 1) + "\n[cut]", InputTrim.fit(raw, least - 1).text());
  }

  @Test
  @DisplayName("JSON that fits exactly once its noise is gone is whole and not counted as cut")
  void leanJsonOfExactlyTheLimit() {
    final String lean = "{\"a\":\"" + "x".repeat(300) + "\"}";
    final String raw = "{\"url\":\"u\",\"a\":\"" + "x".repeat(300) + "\"}";
    assertEquals(new Trimmed(lean, raw.length(), false), InputTrim.fit(raw, lean.length()));
  }

  @Test
  @DisplayName("only an object or a list is read as JSON: a quoted text or a number is cut as text")
  void scalarsAreText() {
    final String quoted = "\"" + "q".repeat(600) + "\"";
    assertEquals(quoted.substring(0, 300) + "\n[cut]", InputTrim.fit(quoted, 300).text());
    final String digits = "7".repeat(40);
    assertEquals(digits.substring(0, 10) + "\n[cut]", InputTrim.fit(digits, 10).text());
  }
}
