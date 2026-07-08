package com.lantz.airouter.tools;

import com.lantz.airouter.utils.ToolMode;
import com.lantz.mcpserver.ToolExecutor;
import com.lantz.mcpserver.pojo.ToolDefinition;
import com.lantz.mcpserver.pojo.ToolParameter;
import java.util.List;
import java.util.function.Predicate;

/**
 * Extends {@link ToolDefinition} with cluster-specific metadata.
 *
 * <p>Adds a {@link #needsNarration()} flag and a {@link #usage()} mode. {@link #source()} is
 * inherited from {@link ToolDefinition} and identifies which MCP server or system owns the tool.
 * Externally loaded tool definitions (from the MCP protocol) already carry a {@code source} value
 * set by {@code McpClientSupport}; {@link #from(ToolDefinition)} is used to promote them into
 * cluster-aware ones.
 */
public final class ClusterToolDefinition extends ToolDefinition {

  private final boolean needsNarration;
  private final ToolMode usage;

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
    super(name, description, parameters, matcher, executor, source);
    this.needsNarration = needsNarration;
    this.usage = usage;
  }

  /**
   * Short constructor — defaults {@code needsNarration} to {@code false}, {@code usage} to {@link
   * ToolMode#MCP}, and {@code source} to {@code "internal"}.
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
        name(), description(), parameters(), matcher(), executor(), narration, usage, source());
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
        source());
  }

  // ── Factory ───────────────────────────────────────────────────────────────

  /**
   * Wraps a plain {@link ToolDefinition} as a {@code ClusterToolDefinition} with the given
   * narration flag. {@code usage} defaults to {@link ToolMode#BOTH} — external tools are reachable
   * via the MCP protocol/keyword dispatch AND directly callable by LangChain4j agents wired with
   * {@code AiServices.tools(...)} — unless overridden per tool name via {@code
   * ExternalMcpConfig#TOOL_MODE_MAP}. {@code source} is preserved from the base definition.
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
