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

import static net.blantz.airouter.jobs.BriefingSelectorTest.item;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import net.blantz.airouter.jobs.BriefingRenderer.Shown;
import net.blantz.airouter.jobs.BriefingSelector.Story;
import net.blantz.airouter.jobs.FeedItems.Item;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("BriefingRenderer")
class BriefingRendererTest {

  private final Item lead = item("macrumors", "iPhone <18>", "http://m.com/a", 1);
  private final Item other = item("9to5mac", "same", "https://n.com/b", 1);
  private final Item bare =
      new Item("bbc", "No link", "", "", Instant.parse("2026-11-22T10:00:00Z"));
  private final Item badLink = item("x", "Script", "javascript:alert(1)", 1);
  private final List<Shown> sections =
      List.of(
          new Shown(
              "Apple & Macs",
              "Apple said \"hi\".",
              new MoreReading.Link("Background", "https://wiki.org/x"),
              List.of(
                  new Story(lead, List.of(other, item("y", "o", "", 1))),
                  new Story(bare, List.of()),
                  new Story(badLink, List.of()))),
          new Shown("Quiet", "", null, List.of(new Story(bare, List.of()))));

  @Test
  @DisplayName("HTML escapes everything, links only http(s), and shows overview and more reading")
  void html() {
    final String h = BriefingRenderer.html("Briefing", "3 stories", sections);
    assertTrue(h.contains("Apple &amp; Macs"));
    assertTrue(h.contains("iPhone &lt;18&gt;"));
    assertTrue(h.contains("Apple said &quot;hi&quot;."));
    assertTrue(h.contains("More reading: <a href=\"https://wiki.org/x\""));
    assertTrue(h.contains("<strong>No link</strong>"));
    assertTrue(h.contains("href=\"#\""));
    assertFalse(h.contains("javascript:"));
    assertEquals("&#39;", BriefingRenderer.esc("'"));
  }

  @Test
  @DisplayName("the HTML shows only the parts a topic and a story have")
  void theHtmlShowsOnlyThePartsThereAre() {
    final String h = BriefingRenderer.html("Briefing", "3 stories", sections);
    // An overview where there is one, and no empty paragraph for the topic without.
    assertTrue(h.contains("<p style=\"margin:0 0 8px\">Apple said &quot;hi&quot;.</p>"));
    assertFalse(h.contains("<p style=\"margin:0 0 8px\"></p>"));
    // A plain http link is a link too.
    assertTrue(
        h.contains("<a href=\"http://m.com/a\" style=\"color:#1a5fb4\">iPhone &lt;18&gt;</a>"));
    assertTrue(h.contains("<br><span style=\"color:#444\">sum iPhone &lt;18&gt;</span>"));
    assertFalse(h.contains("<span style=\"color:#444\"></span>"));
    // Only the story told by other sources has an "Also" line: a link where the source gave one.
    assertEquals(1, h.split("Also: ", -1).length - 1);
    assertTrue(
        h.contains(
            "Also: <a href=\"https://n.com/b\" style=\"color:#1a5fb4\">9to5mac</a>,"
                + " y</span></li>"));
  }

  @Test
  @DisplayName("the text twin lists the same stories and links, with no line for a missing part")
  void text() {
    assertEquals(
        "Briefing\n3 stories\n"
            + "\n== Apple & Macs ==\nApple said \"hi\".\n"
            + "More reading: Background <https://wiki.org/x>\n"
            + "\n- iPhone <18> (macrumors)\n  sum iPhone <18>\n  http://m.com/a\n"
            + "  also 9to5mac: https://n.com/b\n  also y\n"
            + "\n- No link (bbc)\n"
            + "\n- Script (x)\n  sum Script\n  javascript:alert(1)\n"
            + "\n== Quiet ==\n"
            + "\n- No link (bbc)\n",
        BriefingRenderer.text("Briefing", "3 stories", sections));
  }
}
