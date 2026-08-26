package com.lantz.airouter.skills;

import com.lantz.airouter.config.SkillsConfig;
import com.lantz.airouter.plugins.PluginProperties;
import com.lantz.airouter.skills.override.ClassPathSkillLoader;
import com.lantz.airouter.skills.override.Skill;
import com.lantz.airouter.skills.override.SkillResource;
import com.lantz.airouter.skills.override.Skills;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Loads the Agent Skills bundled under {@code src/main/resources/skills/} — plus any skills
 * contributed by plugins under {@code src/main/resources/plugins/} — at startup and exposes them to
 * the cluster.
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
 * <p>Drop a new built-in skill in by creating {@code
 * src/main/resources/skills/<your-skill>/SKILL.md} (YAML front matter {@code name}/{@code
 * description} + instructions); it is picked up on the next start. A plugin's skill at {@code
 * src/main/resources/plugins/<name>/SKILL.md} is only loaded if {@code plugins.entries[*].name} in
 * {@link PluginProperties} has a matching entry (the plugin must be "installed"), and is then
 * excluded if {@code skills.disabled-names[*]} or {@code skills.disabled-plugins[*]} in {@link
 * SkillsConfig} names it.
 *
 * <p>This class is Ai-router-specific glue and is not a candidate for replacement on a LangChain4j
 * upgrade. The {@code com.lantz.airouter.skills.override.*} types it imports were originally meant
 * as a temporary stand-in for the official {@code dev.langchain4j.skills.*} module, swapped once
 * that module became available — but investigation (as of LangChain4j 1.19.0, where the module
 * first shipped) found the official types are not behavior-compatible, not merely API-compatible:
 *
 * <ul>
 *   <li>{@code dev.langchain4j.skills.ClassPathSkillLoader.loadSkills(String)} throws {@code
 *       IllegalArgumentException("name cannot be null or blank")} for any skill directory whose
 *       {@code SKILL.md} lacks YAML front matter — it has no directory-name fallback, and one bad
 *       skill aborts the whole batch (verified live: throws when loading a fixture set containing a
 *       front-matter-less {@code SKILL.md}, a case this registry explicitly supports and tests
 *       for).
 *   <li>{@code dev.langchain4j.skills.Skills.from(...)} throws {@code
 *       IllegalArgumentException("skills cannot be null or empty")} on an empty list — but "no
 *       skills bundled" is this registry's default, tested state ({@code isEmpty()} must return
 *       {@code true} without throwing).
 *   <li>The official {@code Skills} is a heavier {@code ToolProvider} factory built for {@code
 *       AiServices.builder().toolProviders(skills.toolProvider())} wiring — a different integration
 *       model than this app's hand-rolled MCP {@code activate_skill} tool (see "Agent Skills" in
 *       {@code CLAUDE.md}); it has no {@code find(name)}/{@code isEmpty()} equivalent to what
 *       {@link #activate(String)} and {@link #isEmpty()} need.
 * </ul>
 *
 * The {@code override} package's lenient behavior (directory-name fallback, empty-list tolerance)
 * is therefore intentional and load-bearing, not a placeholder — do not swap it for the official
 * module without re-verifying these specific gaps have closed in whatever version is current then.
 */
@Component
public class SkillRegistry {

  private static final Logger log = LoggerFactory.getLogger(SkillRegistry.class);

  private final Skills skills;

  /**
   * Loads only built-in skills from the given base path — no plugin skills, no exclusion list. Kept
   * so existing single-argument call sites (largely tests) continue to work unchanged.
   *
   * @param basePath classpath base directory for skills (default {@code skills}, i.e. {@code
   *     src/main/resources/skills/}); configurable via {@code skills.base-path}
   */
  public SkillRegistry(final String basePath) {
    this(basePath, null, new PluginProperties(), new SkillsConfig());
  }

  /**
   * Loads built-in skills from {@code basePath}, merges in plugin skills from {@code
   * pluginsBasePath} (only for plugins with a matching entry in {@code pluginProperties}), then
   * excludes anything named in {@code skillsConfig}'s combined disabled set.
   *
   * @param basePath classpath base directory for built-in skills; configurable via {@code
   *     skills.base-path}
   * @param pluginsBasePath classpath base directory for plugin skills, or {@code null}/blank to
   *     skip plugin-skill loading entirely; configurable via {@code skills.plugins-base-path}
   * @param pluginProperties the installed-plugin whitelist — a plugin skill is only eligible if its
   *     name matches a {@code plugins.entries[*].name} here
   * @param skillsConfig the disabled-name/disabled-plugin exclusion list, applied to every
   *     discovered skill (built-in or plugin)
   */
  @Autowired
  public SkillRegistry(
      @Value("${skills.base-path:skills}") final String basePath,
      @Value("${skills.plugins-base-path:plugins}") final String pluginsBasePath,
      final PluginProperties pluginProperties,
      final SkillsConfig skillsConfig) {
    final List<Skill> merged = new ArrayList<>(ClassPathSkillLoader.loadSkills(basePath));
    if (pluginsBasePath != null && !pluginsBasePath.isBlank()) {
      final Set<String> installedPlugins =
          pluginProperties.getEntries().stream()
              .map(PluginProperties.Entry::getName)
              .collect(Collectors.toSet());
      ClassPathSkillLoader.loadSkills(pluginsBasePath).stream()
          .filter(s -> installedPlugins.contains(s.name()))
          .forEach(merged::add);
    }
    final Set<String> disabled = skillsConfig.disabledSkillNames();
    merged.removeIf(s -> disabled.contains(s.name()));
    this.skills = Skills.from(merged);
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
