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
 * <p>Adds a {@link #needsNarration()} flag, a {@link #usage()} mode, and a {@link #source()} tag.
 * Externally loaded tool definitions (from the MCP protocol) carry none of these; use {@link
 * #from(ToolDefinition, boolean)} to promote them into cluster-aware ones.
 */
public final class ClusterToolDefinition extends ToolDefinition {

  private final boolean needsNarration;
  private final ToolMode usage;
  private final String source;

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
   * @param source tag identifying where this tool came from (e.g. {@code "internal"}, {@code
   *     "external"})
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
    super(name, description, parameters, matcher, executor);
    this.needsNarration = needsNarration;
    this.usage = usage;
    this.source = source;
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

  /** Returns which dispatch paths this tool participates in. */
  public ToolMode usage() {
    return usage;
  }

  /** Returns the tag identifying where this tool came from. */
  public String source() {
    return source;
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
        name(), description(), parameters(), matcher(), executor(), narration, usage, source);
  }

  // ── Factory ───────────────────────────────────────────────────────────────

  /**
   * Wraps a plain {@link ToolDefinition} as a {@code ClusterToolDefinition} with the given
   * narration flag. {@code usage} defaults to {@link ToolMode#MCP} and {@code source} to {@code
   * "internal"}.
   *
   * @param base the source definition; must not be {@code null}
   * @param narration the desired narration flag
   * @return a new {@code ClusterToolDefinition} with the same fields as {@code base}
   */
  public static ClusterToolDefinition from(final ToolDefinition base, final boolean narration) {
    return new ClusterToolDefinition(
        base.name(),
        base.description(),
        base.parameters(),
        base.matcher(),
        base.executor(),
        narration,
        ToolMode.MCP,
        "internal");
  }
}
