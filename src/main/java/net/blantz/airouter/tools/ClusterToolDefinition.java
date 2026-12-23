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
package net.blantz.airouter.tools;

import java.util.List;
import java.util.function.Predicate;
import net.blantz.airouter.utils.ToolMode;
import net.blantz.mcp.api.ToolDefinition;
import net.blantz.mcp.api.ToolExecutor;
import net.blantz.mcp.api.ToolParameter;

/**
 * Extends {@link ToolDefinition} with cluster-specific metadata.
 *
 * <p>Adds a {@link #needsNarration()} flag, a {@link #requiresConfirmation()} flag, and a {@link
 * #usage()} mode. {@link #source()} is inherited from {@link ToolDefinition} and identifies which
 * MCP server or system owns the tool. Externally loaded tool definitions (from the MCP protocol)
 * already carry a {@code source} value set by {@code McpClientSupport}; {@link
 * #from(ToolDefinition)} is used to promote them into cluster-aware ones.
 */
public final class ClusterToolDefinition extends ToolDefinition {

  private final boolean needsNarration;
  private final ToolMode usage;
  private final boolean requiresConfirmation;

  /**
   * Full constructor with all cluster-specific fields.
   *
   * @param name the MCP tool identifier; must not be {@code null}
   * @param description LLM-readable description; must not be {@code null}
   * @param parameters ordered list of {@link ToolParameter} instances
   * @param matcher predicate that returns {@code true} when a prompt warrants calling this tool
   * @param executor implementation that performs the tool's work; must not be {@code null}
   * @param needsNarration {@code true} if the result should be narrated by an LLM before returning
   * @param usage which dispatch paths this tool participates in
   * @param source tag identifying where this tool came from (e.g. {@code "internal"}, a server
   *     name)
   * @param requiresConfirmation {@code true} if a matched call must be confirmed by the user before
   *     it is executed, for clients with no native tool-approval step of their own
   */
  public ClusterToolDefinition(
      final String name,
      final String description,
      final List<ToolParameter> parameters,
      final Predicate<String> matcher,
      final ToolExecutor executor,
      final boolean needsNarration,
      final ToolMode usage,
      final String source,
      final boolean requiresConfirmation) {
    super(name, description, parameters, matcher, executor, source);
    this.needsNarration = needsNarration;
    this.usage = usage;
    this.requiresConfirmation = requiresConfirmation;
  }

  /**
   * Full constructor, defaulting {@code requiresConfirmation} to {@code false}.
   *
   * @param name the MCP tool identifier; must not be {@code null}
   * @param description LLM-readable description; must not be {@code null}
   * @param parameters ordered list of {@link ToolParameter} instances
   * @param matcher predicate that returns {@code true} when a prompt warrants calling this tool
   * @param executor implementation that performs the tool's work; must not be {@code null}
   * @param needsNarration {@code true} if the result should be narrated by an LLM before returning
   * @param usage which dispatch paths this tool participates in
   * @param source tag identifying where this tool came from (e.g. {@code "internal"}, a server
   *     name)
   */
  public ClusterToolDefinition(
      final String name,
      final String description,
      final List<ToolParameter> parameters,
      final Predicate<String> matcher,
      final ToolExecutor executor,
      final boolean needsNarration,
      final ToolMode usage,
      final String source) {
    this(name, description, parameters, matcher, executor, needsNarration, usage, source, false);
  }

  /**
   * Short constructor — defaults {@code needsNarration} and {@code requiresConfirmation} to {@code
   * false}, {@code usage} to {@link ToolMode#MCP}, and {@code source} to {@code "internal"}.
   *
   * @param name the MCP tool identifier; must not be {@code null}
   * @param description LLM-readable description; must not be {@code null}
   * @param parameters ordered list of {@link ToolParameter} instances
   * @param matcher predicate that returns {@code true} when a prompt warrants calling this tool
   * @param executor implementation that performs the tool's work; must not be {@code null}
   */
  public ClusterToolDefinition(
      final String name,
      final String description,
      final List<ToolParameter> parameters,
      final Predicate<String> matcher,
      final ToolExecutor executor) {
    this(name, description, parameters, matcher, executor, false, ToolMode.MCP, "internal");
  }

  // ── Accessors ─────────────────────────────────────────────────────────────

  /** {@inheritDoc} Returns the cluster-specific narration flag set at construction time. */
  @Override
  public boolean needsNarration() {
    return needsNarration;
  }

  /**
   * Returns which dispatch paths this tool participates in.
   *
   * @return the {@link ToolMode} set at construction time
   */
  public ToolMode usage() {
    return usage;
  }

  /**
   * Returns {@code true} if a prompt-matched call to this tool must be confirmed by the user before
   * it is executed, rather than dispatched automatically.
   *
   * <p>Claude Code and other real Anthropic-API clients already gate MCP tool calls behind their
   * own permission UI, so this only matters for the auto-execute keyword-dispatch path used by
   * clients with no such step (OpenWebUI, Ollama CLI, Continue.dev, the React app, and the
   * non-streaming Anthropic path) — see {@code KeywordToolDispatcher#dispatchMcpTool}.
   *
   * @return the confirmation flag set at construction time
   */
  public boolean requiresConfirmation() {
    return requiresConfirmation;
  }

  // ── Copy-with-change ──────────────────────────────────────────────────────

  /**
   * Returns a copy of this definition with {@code needsNarration} set to the given value. All other
   * fields are unchanged.
   *
   * @param narration the desired narration flag
   * @return a new {@code ClusterToolDefinition} identical to this one except for the narration flag
   */
  public ClusterToolDefinition withNarration(final boolean narration) {
    return new ClusterToolDefinition(
        name(),
        description(),
        parameters(),
        matcher(),
        executor(),
        narration,
        usage,
        source(),
        requiresConfirmation);
  }

  /**
   * Returns a copy of this definition with {@code usage} set to the given value. All other fields
   * are unchanged.
   *
   * @param newUsage the desired dispatch mode
   * @return a new {@code ClusterToolDefinition} identical to this one except for the usage mode
   */
  public ClusterToolDefinition withUsage(final ToolMode newUsage) {
    return new ClusterToolDefinition(
        name(),
        description(),
        parameters(),
        matcher(),
        executor(),
        needsNarration,
        newUsage,
        source(),
        requiresConfirmation);
  }

  /**
   * Returns a copy of this definition with {@code requiresConfirmation} set to the given value. All
   * other fields are unchanged.
   *
   * @param confirmation the desired confirmation flag
   * @return a new {@code ClusterToolDefinition} identical to this one except for the confirmation
   *     flag
   */
  public ClusterToolDefinition withConfirmation(final boolean confirmation) {
    return new ClusterToolDefinition(
        name(),
        description(),
        parameters(),
        matcher(),
        executor(),
        needsNarration,
        usage,
        source(),
        confirmation);
  }

  // ── Factory ───────────────────────────────────────────────────────────────

  /**
   * Wraps a plain {@link ToolDefinition} as a {@code ClusterToolDefinition} with the given
   * narration flag. {@code usage} defaults to {@link ToolMode#BOTH} — external tools are reachable
   * via the MCP protocol/keyword dispatch AND directly callable by LangChain4j agents wired with
   * {@code AiServices.tools(...)} — unless overridden per tool name via {@code
   * ToolConfig#TOOL_MODE_MAP}. {@code source} is preserved from the base definition. {@code
   * requiresConfirmation} defaults to {@code false} — {@link
   * net.blantz.airouter.tools.ToolConfig#filterTools(List)} is what actually turns it on for
   * external tools that need it.
   *
   * @param base the source definition; must not be {@code null}
   * @return a new {@code ClusterToolDefinition} with the same fields as {@code base}
   */
  public static ClusterToolDefinition from(final ToolDefinition base) {
    return new ClusterToolDefinition(
        base.name(),
        base.description(),
        base.parameters(),
        base.matcher(),
        base.executor(),
        false,
        ToolMode.BOTH,
        base.source());
  }
}
