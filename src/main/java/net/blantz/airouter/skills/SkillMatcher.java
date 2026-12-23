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
package net.blantz.airouter.skills;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.CosineSimilarity;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import net.blantz.airouter.metrics.RouterMeters;
import net.blantz.airouter.metrics.Spans;
import net.blantz.airouter.skills.override.Skill;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Activates Agent Skills for local chat by putting a matching skill's instructions in front of the
 * model ("match and inject", option A in {@code documentation/Skills_Activation_Design.md}). The
 * local agents never call tools, so they can't use {@code activate_skill}; the router decides for
 * them.
 *
 * <p>A skill matches a prompt when the prompt names it ({@code /name}, or the name as a whole word)
 * or when the prompt's embedding is at least {@code skills.inject.min-score} similar to the skill's
 * {@code name + description}. At most {@code skills.inject.max-skills} skills are injected, best
 * first, each capped at {@code skills.inject.max-chars}.
 */
@Component
public class SkillMatcher {

  private static final Logger log = LoggerFactory.getLogger(SkillMatcher.class);

  private final List<Entry> entries = new ArrayList<>();
  private final EmbeddingModel embeddings;
  private final boolean enabled;
  private final double minScore;
  private final int maxSkills;
  private final int maxChars;

  /** A skill with its name pattern and embedded description. */
  private record Entry(Skill skill, Pattern named, Embedding embedding) {}

  /** A matched skill and its score (1.0 when the prompt names it). */
  record Match(Skill skill, double score) {}

  /**
   * Embeds every skill's name and description once.
   *
   * @param registry the loaded skills
   * @param embeddings the embedding model (the router's MiniLM)
   * @param enabled {@code skills.inject.enabled}
   * @param minScore {@code skills.inject.min-score}
   * @param maxSkills {@code skills.inject.max-skills}
   * @param maxChars {@code skills.inject.max-chars}
   */
  public SkillMatcher(
      final SkillRegistry registry,
      final EmbeddingModel embeddings,
      @Value("${skills.inject.enabled:true}") final boolean enabled,
      @Value("${skills.inject.min-score:0.5}") final double minScore,
      @Value("${skills.inject.max-skills:1}") final int maxSkills,
      @Value("${skills.inject.max-chars:8000}") final int maxChars) {
    this.embeddings = embeddings;
    this.enabled = enabled;
    this.minScore = minScore;
    this.maxSkills = maxSkills;
    this.maxChars = maxChars;
    if (!enabled) return;
    for (final Skill skill : registry.skills()) {
      final String text =
          skill.name() + ": " + (skill.description() == null ? "" : skill.description());
      entries.add(
          new Entry(
              skill,
              Pattern.compile(
                  "(?<![\\w-])/?"
                      + Pattern.quote(skill.name().toLowerCase(Locale.ROOT))
                      + "(?![\\w-])"),
              embeddings.embed(text).content()));
    }
  }

  /**
   * Returns the skills that match a prompt, best first.
   *
   * @param prompt the user prompt
   * @return up to {@code max-skills} matches; empty when none match or injection is off
   */
  List<Match> match(final String prompt) {
    if (entries.isEmpty() || prompt == null || prompt.isBlank()) return List.of();
    final String lower = prompt.toLowerCase(Locale.ROOT);
    final Embedding query = embeddings.embed(prompt).content();
    final List<Match> matches = new ArrayList<>();
    for (final Entry entry : entries) {
      final double score =
          entry.named().matcher(lower).find()
              ? 1.0
              : CosineSimilarity.between(query, entry.embedding());
      if (score >= minScore) matches.add(new Match(entry.skill(), score));
    }
    return matches.stream()
        .sorted(Comparator.comparingDouble(Match::score).reversed())
        .limit(Math.max(0, maxSkills))
        .toList();
  }

  /**
   * Returns the prompt followed by any matching skill's instructions, or the prompt unchanged when
   * nothing matches. A failure to match leaves the prompt unchanged.
   *
   * @param prompt the user prompt
   * @return the prompt to send to the model
   */
  public String inject(final String prompt) {
    if (!enabled) return prompt;
    final List<Match> matches;
    try {
      matches = match(prompt);
    } catch (RuntimeException e) {
      log.warn("Skills: matching failed — {}", e.getMessage());
      return prompt;
    }
    if (matches.isEmpty()) return prompt;
    log.info(
        "Skills: injecting {}",
        matches.stream()
            .map(m -> m.skill().name() + String.format(Locale.ROOT, " (%.2f)", m.score()))
            .toList());
    // The request comes first: retrievers embed the whole message and MiniLM reads only its first
    // ~256 tokens, so a skill placed in front would steer every RAG and code-search lookup.
    final StringBuilder sb =
        new StringBuilder(prompt)
            .append(
                "\n\n---\nFollow these skill instructions when answering the request above. Don't"
                    + " mention them unless asked.\n\n");
    for (final Match m : matches) {
      RouterMeters.skill(m.skill().name());
      Spans.tag("skill", m.skill().name());
      String text = SkillRegistry.render(m.skill());
      if (text.length() > maxChars) text = text.substring(0, maxChars) + "\n[…truncated]";
      sb.append("<skill name=\"").append(m.skill().name()).append("\">\n");
      sb.append(text).append("\n</skill>\n");
    }
    return sb.toString().stripTrailing();
  }
}
