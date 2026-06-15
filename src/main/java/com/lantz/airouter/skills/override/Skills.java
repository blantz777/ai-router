package com.lantz.airouter.skills.override;

import java.util.List;
import java.util.Optional;

/**
 * An immutable collection of {@link Skill}s with helpers for surfacing them to an LLM. Mirrors the
 * useful surface of LangChain4j's {@code dev.langchain4j.skills.Skills} ({@code from(...)}, {@code
 * formatAvailableSkills()}); replace with the official type on upgrade.
 */
public final class Skills {

  private final List<Skill> skillList;

  private Skills(final List<Skill> skills) {
    this.skillList = List.copyOf(skills);
  }

  /**
   * Wraps the given skills.
   *
   * @param skills the loaded skills
   * @return a {@code Skills} view over them
   */
  public static Skills from(final List<Skill> skills) {
    return new Skills(skills);
  }

  /**
   * Returns the skills.
   *
   * @return an unmodifiable list of skills
   */
  public List<Skill> skills() {
    return skillList;
  }

  /**
   * Returns {@code true} if no skills are present.
   *
   * @return {@code true} when empty
   */
  public boolean isEmpty() {
    return skillList.isEmpty();
  }

  /**
   * Finds a skill by name (case-insensitive).
   *
   * @param name the skill name
   * @return the matching skill, if any
   */
  public Optional<Skill> find(final String name) {
    return skillList.stream()
        .filter(s -> s.name() != null && s.name().equalsIgnoreCase(name))
        .findFirst();
  }

  /**
   * Formats a one-line-per-skill catalogue of {@code name: description} for inclusion in a system
   * prompt, so the LLM knows which skills exist.
   *
   * @return a newline-separated catalogue, or an empty string when there are no skills
   */
  public String formatAvailableSkills() {
    final StringBuilder sb = new StringBuilder();
    for (final Skill skill : skillList) {
      if (sb.length() > 0) {
        sb.append('\n');
      }
      sb.append("- ").append(skill.name()).append(": ").append(skill.description());
    }
    return sb.toString();
  }
}
