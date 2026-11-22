package com.lantz.airouter.jobs;

import static com.lantz.airouter.jobs.BriefingSelectorTest.item;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.lantz.airouter.jobs.BriefingRenderer.Shown;
import com.lantz.airouter.jobs.BriefingSelector.Story;
import com.lantz.airouter.jobs.FeedItems.Item;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("BriefingRenderer")
class BriefingRendererTest {

  private final Item lead = item("macrumors", "iPhone <18>", "https://m.com/a", 1);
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
    assertTrue(h.contains("Also: <a href=\"https://n.com/b\""));
    assertTrue(h.contains("<strong>No link</strong>"));
    assertTrue(h.contains("href=\"#\""));
    assertFalse(h.contains("javascript:"));
    assertEquals("&#39;", BriefingRenderer.esc("'"));
  }

  @Test
  @DisplayName("the text twin lists the same stories and links")
  void text() {
    final String t = BriefingRenderer.text("Briefing", "3 stories", sections);
    assertTrue(t.startsWith("Briefing\n3 stories\n"));
    assertTrue(t.contains("== Apple & Macs =="));
    assertTrue(t.contains("More reading: Background <https://wiki.org/x>"));
    assertTrue(t.contains("- iPhone <18> (macrumors)\n  sum iPhone <18>\n  https://m.com/a\n"));
    assertTrue(t.contains("  also 9to5mac: https://n.com/b\n  also y\n"));
    assertTrue(t.contains("- No link (bbc)\n"));
  }
}
