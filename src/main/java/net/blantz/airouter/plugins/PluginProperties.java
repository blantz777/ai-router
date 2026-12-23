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
package net.blantz.airouter.plugins;

import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Binds {@code plugins.entries[*]} — the statically configured plugin bundles the router connects
 * to at startup via {@link PluginRegistry}.
 *
 * <p>A plugin entry defines, at most, one MCP tool connection (HTTP or stdio-jar, or both). Each
 * entry's {@code name} doubles as the key {@link net.blantz.airouter.config.SkillsConfig} matches
 * against to allow/deny the plugin's skill, and as the whitelist {@code SkillRegistry} checks
 * before loading a {@code plugins/<name>/SKILL.md} — a plugin's skill is only ever considered if an
 * entry with that exact name exists here, whether or not {@code enabled} is {@code true}.
 *
 * <p>Example ({@code tools.properties}):
 *
 * <pre>
 * plugins.entries[0].name=weather-plugin
 * plugins.entries[0].stdio-jar=plugins/weather-plugin.jar
 *
 * plugins.entries[1].name=github-tools
 * plugins.entries[1].mcp-url=https://api.githubcopilot.com
 * plugins.entries[1].headers[0]=Authorization: Bearer ${GITHUB_PAT}
 * </pre>
 *
 * <p>An empty list (the default) means no plugins are connected.
 */
@Configuration
@ConfigurationProperties(prefix = "plugins")
@SuppressWarnings("PMD.DataClass")
public class PluginProperties {

  /** Creates an empty properties holder; Spring populates it from {@code plugins.*}. */
  public PluginProperties() {}

  private List<Entry> entries = new ArrayList<>();

  /**
   * Returns the configured plugin entries.
   *
   * @return the entry list; never {@code null}, empty when none configured
   */
  public List<Entry> getEntries() {
    return entries;
  }

  /**
   * Sets the configured plugin entries.
   *
   * @param entries the entry list
   */
  public void setEntries(final List<Entry> entries) {
    this.entries = entries == null ? new ArrayList<>() : entries;
  }

  /** Definition of a single plugin bundle. */
  @SuppressWarnings("PMD.DataClass")
  public static class Entry {

    /** Creates a plugin entry with default values; Spring populates it from properties. */
    public Entry() {}

    private String name = "plugin";
    private boolean enabled = true;
    private String mcpUrl = "";
    private String stdioJar = "";
    private @Nullable Integer timeoutSeconds;
    private List<String> headers = new ArrayList<>();

    /**
     * Returns the plugin's name — also its skill-matching key and the display name used for MCP
     * client logs / dashboard keys.
     *
     * @return the plugin name
     */
    public String getName() {
      return name;
    }

    /**
     * Sets the plugin's name.
     *
     * @param name the plugin name
     */
    public void setName(final String name) {
      this.name = name;
    }

    /**
     * Returns whether this plugin's tool connection(s) should be made on startup. Does not affect
     * whether the plugin's skill loads — see {@link net.blantz.airouter.config.SkillsConfig}.
     *
     * @return {@code true} if the plugin's tools should be connected
     */
    public boolean isEnabled() {
      return enabled;
    }

    /**
     * Sets whether this plugin's tool connection(s) should be made on startup.
     *
     * @param enabled {@code true} to connect this plugin's tools
     */
    public void setEnabled(final boolean enabled) {
      this.enabled = enabled;
    }

    /**
     * Returns the HTTP MCP server base URL, or blank if this plugin has no HTTP tool connection.
     *
     * @return the base URL, or blank
     */
    public String getMcpUrl() {
      return mcpUrl;
    }

    /**
     * Sets the HTTP MCP server base URL.
     *
     * @param mcpUrl the base URL
     */
    public void setMcpUrl(final String mcpUrl) {
      this.mcpUrl = mcpUrl == null ? "" : mcpUrl;
    }

    /**
     * Returns the classpath-relative stdio jar path (e.g. {@code "plugins/weather-plugin.jar"}), or
     * blank if this plugin has no stdio tool connection.
     *
     * @return the classpath jar path, or blank
     */
    public String getStdioJar() {
      return stdioJar;
    }

    /**
     * Sets the classpath-relative stdio jar path.
     *
     * @param stdioJar the classpath jar path
     */
    public void setStdioJar(final String stdioJar) {
      this.stdioJar = stdioJar == null ? "" : stdioJar;
    }

    /**
     * Returns the per-tool-call timeout in seconds, or {@code null} to inherit {@code
     * plugins.tool-timeout-seconds}.
     *
     * @return the timeout in seconds, or {@code null}
     */
    public @Nullable Integer getTimeoutSeconds() {
      return timeoutSeconds;
    }

    /**
     * Sets the per-tool-call timeout in seconds.
     *
     * @param timeoutSeconds the timeout in seconds, or {@code null} to inherit the global default
     */
    public void setTimeoutSeconds(final @Nullable Integer timeoutSeconds) {
      this.timeoutSeconds = timeoutSeconds;
    }

    /**
     * Returns the extra HTTP headers ({@code "Name: Value"} form) sent on every request. Only
     * applies to the {@code mcp-url} (HTTP) connection.
     *
     * @return the header list; never {@code null}
     */
    public List<String> getHeaders() {
      return headers;
    }

    /**
     * Sets the extra HTTP headers ({@code "Name: Value"} form) sent on every request.
     *
     * @param headers the header list
     */
    public void setHeaders(final List<String> headers) {
      this.headers = headers == null ? new ArrayList<>() : headers;
    }
  }
}
