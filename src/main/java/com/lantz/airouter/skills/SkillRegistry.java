package com.lantz.airouter.skills;

import com.lantz.airouter.skills.override.ClassPathSkillLoader;
import com.lantz.airouter.skills.override.Skill;
import com.lantz.airouter.skills.override.SkillResource;
import com.lantz.airouter.skills.override.Skills;
import java.util.List;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Loads the Agent Skills bundled under {@code src/main/resources/skills/} at startup and exposes
 * them to the cluster.
 *
 * <p>Two integration points use this registry:
 *
 * <ul>
 *   <li>{@code ClusterConfig.getSystemMessage()} appends {@link #catalogForSystemPrompt()} so chat
 *       sessions / {@code @AiService} agents are aware of the available skills.
 *   <li>{@code ClusterMcpTools} registers an {@code activate_skill} tool backed by {@link
 *       #activate(String)} so the model can pull a skill's full instructions on demand
 *       (Agent-Skills "tool mode").
 * </ul>
 *
 * <p>Drop a new skill in by creating {@code src/main/resources/skills/<your-skill>/SKILL.md} (YAML
 * front matter {@code name}/{@code description} + instructions); it is picked up on the next start.
 *
 * <p>This class is Ai-router-specific glue and is NOT replaced on a LangChain4j upgrade; only the
 * {@code com.lantz.airouter.skills.override.*} types it imports are. To adopt the official module,
 * swap those imports for {@code dev.langchain4j.skills.*}.
 */
@Component
public class SkillRegistry {

  private static final Logger log = LoggerFactory.getLogger(SkillRegistry.class);

  private final Skills skills;

  /**
   * Loads skills from the configured classpath base directory.
   *
   * @param basePath classpath base directory for skills (default {@code skills}, i.e. {@code
   *     src/main/resources/skills/}); configurable via {@code skills.base-path}
   */
  public SkillRegistry(@Value("${skills.base-path:skills}") final String basePath) {
    this.skills = Skills.from(ClassPathSkillLoader.loadSkills(basePath));
    log.info(
        "SkillRegistry: {} skill(s) available{}",
        skills.skills().size(),
        skills.isEmpty() ? "" : " — " + names());
  }

  /**
   * Returns {@code true} if no skills are loaded.
   *
   * @return {@code true} when empty
   */
  public boolean isEmpty() {
    return skills.isEmpty();
  }

  /**
   * Returns the loaded skills.
   *
   * @return an unmodifiable list of skills
   */
  public List<Skill> skills() {
    return skills.skills();
  }

  /**
   * Returns a system-prompt fragment listing the available skills and instructing the model to load
   * one via the {@code activate_skill} tool. Empty when no skills are present, so it can be
   * appended unconditionally.
   *
   * @return the catalogue fragment, or an empty string
   */
  public String catalogForSystemPrompt() {
    final String result;
    if (skills.isEmpty()) {
      result = "";
    } else {
      result =
          "\n\nYou have access to the following skills:\n"
              + skills.formatAvailableSkills()
              + "\n\nWhen a user's request matches one of these skills, first call the"
              + " `activate_skill` tool with the skill's name to load its full instructions, then"
              + " follow them.";
    }
    return result;
  }

  /**
   * Returns a named skill's full instructions (the {@code activate_skill} tool backing).
   *
   * @param name the skill name (case-insensitive)
   * @return the skill's rendered instructions, or a message listing available skills if not found
   */
  public String activate(final String name) {
    return skills
        .find(name)
        .map(SkillRegistry::render)
        .orElseGet(() -> "No skill named '" + name + "'. Available skills: " + names());
  }

  private String names() {
    return skills.skills().stream().map(Skill::name).collect(Collectors.joining(", "));
  }

  private static String render(final Skill skill) {
    final StringBuilder sb = new StringBuilder();
    sb.append("# Skill: ").append(skill.name()).append("\n\n").append(skill.content());
    if (!skill.resources().isEmpty()) {
      sb.append("\n\nBundled resources (request by name if needed): ")
          .append(
              skill.resources().stream()
                  .map(SkillResource::name)
                  .collect(Collectors.joining(", ")));
    }
    return sb.toString();
  }
}
