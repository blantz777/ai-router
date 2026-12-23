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

import java.util.List;
import net.blantz.airouter.jobs.BriefingSelector.Story;
import net.blantz.airouter.jobs.FeedItems.Item;
import net.blantz.airouter.jobs.MoreReading.Link;
import org.jspecify.annotations.Nullable;

/**
 * The briefing as an email: HTML with inline styles (mail clients drop style sheets) and a plain
 * text twin. Every title, summary and link comes from the feed items and is escaped; the model only
 * writes the overviews, which are escaped too.
 */
final class BriefingRenderer {

  /**
   * One topic as shown.
   *
   * @param topic the heading
   * @param overview the model's few sentences, {@code ""} for none
   * @param more the more-reading link, or {@code null}
   * @param stories the stories, best first
   */
  record Shown(String topic, String overview, @Nullable Link more, List<Story> stories) {}

  private BriefingRenderer() {}

  /**
   * The HTML.
   *
   * @param title the heading ("Morning briefing, Monday 23 November")
   * @param lede the line under it (how many items since when)
   * @param sections the topics
   * @return an HTML document
   */
  static String html(final String title, final String lede, final List<Shown> sections) {
    final StringBuilder h = new StringBuilder(8192);
    h.append("<!doctype html><html><head><meta charset=\"utf-8\"><title>")
        .append(esc(title))
        .append("</title></head>")
        .append("<body style=\"margin:0;padding:16px;background:#f6f6f4;color:#1f1f1f;")
        .append("font:15px/1.5 -apple-system,Helvetica,Arial,sans-serif\">")
        .append("<div style=\"max-width:680px;margin:0 auto\">")
        .append("<h1 style=\"font-size:22px;margin:8px 0 2px\">")
        .append(esc(title))
        .append("</h1><p style=\"margin:0 0 20px;color:#666\">")
        .append(esc(lede))
        .append("</p>");
    for (final Shown s : sections) {
      h.append("<h2 style=\"font-size:18px;margin:24px 0 6px;border-bottom:1px solid #ddd;")
          .append("padding-bottom:4px\">")
          .append(esc(s.topic()))
          .append("</h2>");
      if (!s.overview().isBlank()) {
        h.append("<p style=\"margin:0 0 8px\">").append(esc(s.overview())).append("</p>");
      }
      if (s.more() != null) {
        h.append("<p style=\"margin:0 0 10px;font-size:14px\">More reading: ")
            .append(a(s.more().url(), s.more().title()))
            .append("</p>");
      }
      h.append("<ul style=\"margin:0;padding-left:20px\">");
      for (final Story story : s.stories()) {
        final Item lead = story.lead();
        h.append("<li style=\"margin:0 0 10px\"><strong>")
            .append(lead.link().isBlank() ? esc(lead.title()) : a(lead.link(), lead.title()))
            .append("</strong> <span style=\"color:#888;font-size:13px\">")
            .append(esc(lead.source()))
            .append("</span>");
        if (!lead.summary().isBlank()) {
          h.append("<br><span style=\"color:#444\">").append(esc(lead.summary())).append("</span>");
        }
        if (!story.others().isEmpty()) {
          h.append("<br><span style=\"font-size:13px;color:#666\">Also: ");
          for (int i = 0; i < story.others().size(); i++) {
            final Item o = story.others().get(i);
            if (i > 0) h.append(", ");
            h.append(o.link().isBlank() ? esc(o.source()) : a(o.link(), o.source()));
          }
          h.append("</span>");
        }
        h.append("</li>");
      }
      h.append("</ul>");
    }
    h.append("<p style=\"margin:28px 0 0;color:#999;font-size:12px\">From the feeds ingested on")
        .append(
            " mini3. Summaries by Apple's on-device model; topics and overviews by the cluster's models.")
        .append("</p></div></body></html>");
    return h.toString();
  }

  /**
   * The plain text.
   *
   * @param title the heading
   * @param lede the line under it
   * @param sections the topics
   * @return the text
   */
  static String text(final String title, final String lede, final List<Shown> sections) {
    final StringBuilder t = new StringBuilder(4096);
    t.append(title).append('\n').append(lede).append("\n");
    for (final Shown s : sections) {
      t.append("\n== ").append(s.topic()).append(" ==\n");
      if (!s.overview().isBlank()) t.append(s.overview()).append('\n');
      if (s.more() != null) {
        t.append("More reading: ").append(s.more().title()).append(" <").append(s.more().url());
        t.append(">\n");
      }
      for (final Story story : s.stories()) {
        final Item lead = story.lead();
        t.append("\n- ").append(lead.title()).append(" (").append(lead.source()).append(")\n");
        if (!lead.summary().isBlank()) t.append("  ").append(lead.summary()).append('\n');
        if (!lead.link().isBlank()) t.append("  ").append(lead.link()).append('\n');
        for (final Item o : story.others()) {
          t.append("  also ").append(o.source());
          if (!o.link().isBlank()) t.append(": ").append(o.link());
          t.append('\n');
        }
      }
    }
    return t.toString();
  }

  private static String a(final String url, final String text) {
    final String href = url.startsWith("http://") || url.startsWith("https://") ? url : "#";
    return "<a href=\"" + esc(href) + "\" style=\"color:#1a5fb4\">" + esc(text) + "</a>";
  }

  /**
   * Escapes text for HTML.
   *
   * @param s the text
   * @return it with {@code & < > " '} escaped
   */
  static String esc(final String s) {
    final StringBuilder out = new StringBuilder(s.length() + 16);
    for (final char c : s.toCharArray()) {
      switch (c) {
        case '&' -> out.append("&amp;");
        case '<' -> out.append("&lt;");
        case '>' -> out.append("&gt;");
        case '"' -> out.append("&quot;");
        case '\'' -> out.append("&#39;");
        default -> out.append(c);
      }
    }
    return out.toString();
  }
}
