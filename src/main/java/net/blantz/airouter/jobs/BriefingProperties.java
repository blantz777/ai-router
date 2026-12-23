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

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** The morning briefing's settings, {@code cluster.briefing.*} (cluster-build#11). */
@Configuration
@ConfigurationProperties(prefix = "cluster.briefing")
@Getter
@Setter
@SuppressWarnings("PMD.TooManyFields") // one field per setting
public class BriefingProperties {

  /** Creates the settings; Spring fills them from {@code cluster.briefing.*}. */
  public BriefingProperties() {}

  /** One topic: a heading and a sentence or two the feed items are compared with. */
  @Getter
  @Setter
  public static class Topic {

    /** Creates an empty topic (Spring binding). */
    public Topic() {}

    /**
     * Creates a topic.
     *
     * @param name the heading
     * @param description what it covers, in words like the articles' own
     */
    public Topic(final String name, final String description) {
      this.name = name;
      this.description = description;
    }

    /** The heading. */
    private String name = "";

    /** What it covers, in words like the articles' own. */
    private String description = "";
  }

  /**
   * The time zone of the dates in the briefing; blank for the system's. When it runs is the {@code
   * briefing} job's schedule in {@code jobs.yaml} (cluster-build#9).
   */
  private String zone = "";

  /** The topics, in the order the briefing shows them. */
  private List<Topic> topics = new ArrayList<>();

  /** Only these sources (staging folder names); empty for every source that has feed items. */
  private List<String> sources = new ArrayList<>();

  /** Sources left out. */
  private List<String> excludeSources = new ArrayList<>();

  /** The model that sorts items into topics: its node's Ollama URL; blank to sort by embeddings. */
  private String classifyUrl = "";

  /** The sorting model (gpt-oss:120b, brainiac: the 4B fast model sorted poorly). */
  private String classifyModel = "";

  /** Its {@code num_ctx}: the backend's own, so the model isn't reloaded. */
  private int classifyNumCtx = 32768;

  /** Items per sorting call. */
  private int classifyBatch = 40;

  /** Token cap of one sorting answer (gpt-oss reasons first, which counts). */
  private int classifyNumPredict = 4000;

  /** Timeout of one sorting call (its wait in the node's queue counts). */
  private Duration classifyTimeout = Duration.ofMinutes(10);

  /**
   * When the model gives no answer for an item, it joins the topic whose closest description phrase
   * is at least this similar (all-MiniLM, title and summary); measured 2026-11-22: right matches
   * scored 0.36-0.50, wrong ones up to 0.30.
   */
  private double fallbackMinScore = 0.4;

  /** Stories per topic at most, best first. */
  private int perTopic = 6;

  /** Items this similar (cosine) are one story, listed with each source's link. */
  private double sameStory = 0.8;

  /** How far back the first run looks (no briefing sent yet). */
  private Duration firstLookback = Duration.ofHours(24);

  /** How far back any run looks at most, however long since the last one was sent. */
  private Duration maxLookback = Duration.ofDays(3);

  /** A few sentences per topic from the fast model, above its stories. */
  private boolean overview = true;

  /**
   * The overviews come from the sorting model when there is one (gpt-oss wrote accurate ones; the
   * 4B fast model, 2026-11-22, mixed topics up and made details up), else the fast model.
   */
  private boolean overviewWithClassifier = true;

  /** Token cap of one overview (gpt-oss reasons first, which counts). */
  private int overviewNumPredict = 1500;

  /** A "More reading" link per topic: a web search (SearXNG) for its lead story, elsewhere. */
  private boolean moreReading = true;

  /** Where each briefing is kept as HTML, with the time of the last one sent. */
  private String outDir = System.getProperty("user.home") + "/ai-env/router/jobs";

  /** Briefings kept in {@link #outDir}, newest first. */
  private int keep = 14;

  /**
   * The mail settings file ({@code host}, {@code port}, {@code username}, {@code password}, {@code
   * from}, {@code to}, optional {@code starttls}); without it the briefing is only saved.
   */
  private String mailSettings = System.getProperty("user.home") + "/ai-env/router/smtp.properties";
}
