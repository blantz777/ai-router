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
package net.blantz.airouter.config;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Binds {@code skills.disabled-names[*]} and {@code skills.disabled-plugins[*]} — the exclusion
 * list {@link net.blantz.airouter.skills.SkillRegistry} applies to every skill it discovers, built
 * in or plugin-sourced.
 *
 * <p>{@code disabled-plugins} is a convenience over {@code disabled-names}: a plugin's skill name
 * always equals its plugin name (by convention — plugin {@code SKILL.md} files should not override
 * {@code name:} in front matter), so disabling by plugin name and disabling by skill name are the
 * same operation, just organized two ways for readability. Both lists feed one exclusion set.
 *
 * <p>Example ({@code tools.properties}):
 *
 * <pre>
 * skills.disabled-names[0]=old-builtin-skill
 * skills.disabled-plugins[0]=weather-plugin
 * </pre>
 *
 * <p>Two empty lists (the default) mean every discovered skill is active.
 */
@Configuration
@ConfigurationProperties(prefix = "skills")
@SuppressWarnings("PMD.DataClass")
public class SkillsConfig {

  /** Creates an empty properties holder; Spring populates it from {@code skills.disabled-*}. */
  public SkillsConfig() {}

  private List<String> disabledNames = new ArrayList<>();
  private List<String> disabledPlugins = new ArrayList<>();

  /**
   * Returns the individually disabled skill names.
   *
   * @return the disabled-name list; never {@code null}
   */
  public List<String> getDisabledNames() {
    return disabledNames;
  }

  /**
   * Sets the individually disabled skill names.
   *
   * @param disabledNames the disabled-name list
   */
  public void setDisabledNames(final List<String> disabledNames) {
    this.disabledNames = disabledNames == null ? new ArrayList<>() : disabledNames;
  }

  /**
   * Returns the plugin names whose skill should be excluded.
   *
   * @return the disabled-plugin list; never {@code null}
   */
  public List<String> getDisabledPlugins() {
    return disabledPlugins;
  }

  /**
   * Sets the plugin names whose skill should be excluded.
   *
   * @param disabledPlugins the disabled-plugin list
   */
  public void setDisabledPlugins(final List<String> disabledPlugins) {
    this.disabledPlugins = disabledPlugins == null ? new ArrayList<>() : disabledPlugins;
  }

  /**
   * Returns the union of {@link #getDisabledNames()} and {@link #getDisabledPlugins()} — the full
   * set of skill names to exclude, regardless of which list they were declared in.
   *
   * @return the combined exclusion set; never {@code null}
   */
  public Set<String> disabledSkillNames() {
    final Set<String> combined = new HashSet<>(disabledNames);
    combined.addAll(disabledPlugins);
    return combined;
  }
}
