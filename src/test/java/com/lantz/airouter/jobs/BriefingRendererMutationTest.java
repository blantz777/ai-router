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

@DisplayName("BriefingRenderer (exact)")
class BriefingRendererMutationTest {

  private final Item lead = item("m", "Lead", "http://m.com/a", 1);
  private final Item other = item("n", "same", "https://n.com/b", 1);
  private final Item noLink = new Item("y", "o", "", "", Instant.EPOCH);
  private final Item bare = new Item("bbc", "Bare", "", "", Instant.EPOCH);
  private final List<Shown> sections =
      List.of(
          new Shown(
              "One",
              "Over.",
              null,
              List.of(new Story(lead, List.of(other, noLink)), new Story(bare, List.of()))),
          new Shown("Two", "", null, List.of(new Story(bare, List.of()))));

  @Test
  @DisplayName("the text is exactly the stories, without empty lines for missing parts")
  void text() {
    assertEquals(
        "T\nL\n"
            + "\n== One ==\nOver.\n"
            + "\n- Lead (m)\n  sum Lead\n  http://m.com/a\n  also n: https://n.com/b\n  also y\n"
            + "\n- Bare (bbc)\n"
            + "\n== Two ==\n"
            + "\n- Bare (bbc)\n",
        BriefingRenderer.text("T", "L", sections));
  }

  @Test
  @DisplayName("the HTML shows only the parts there are, http links included")
  void html() {
    final String h = BriefingRenderer.html("T", "L", sections);
    assertTrue(h.contains("<p style=\"margin:0 0 8px\">Over.</p>"));
    assertFalse(h.contains("<p style=\"margin:0 0 8px\"></p>"));
    assertTrue(h.contains("<a href=\"http://m.com/a\" style=\"color:#1a5fb4\">Lead</a>"));
    assertTrue(h.contains("<br><span style=\"color:#444\">sum Lead</span>"));
    assertFalse(h.contains("<span style=\"color:#444\"></span>"));
    assertEquals(1, h.split("Also: ", -1).length - 1);
    assertTrue(
        h.contains(
            "Also: <a href=\"https://n.com/b\" style=\"color:#1a5fb4\">n</a>, y</span></li>"));
    assertTrue(h.contains("<strong>Bare</strong>"));
  }
}
