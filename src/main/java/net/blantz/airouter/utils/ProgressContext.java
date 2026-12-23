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
package net.blantz.airouter.utils;

import java.util.function.Consumer;

/**
 * Thread-local progress sink for long-running MCP tool calls.
 *
 * <p>The streaming path (e.g. {@code ClusterService}) sets a consumer here before calling {@code
 * McpToolProvider.dispatchToolCall()}. Tool implementations (e.g. {@code
 * ClusterTools.reviewDirectory()}) call {@link #get()} and pass progress strings to it so the
 * client sees per-chunk status messages while waiting for a multi-minute operation to complete.
 *
 * <p>Usage pattern (calling side):
 *
 * <pre>{@code
 * ProgressContext.set(msg -> writeNdjsonChunk(out, msg));
 * try {
 *     mcpTools.dispatchToolCall(toolName, args, sessionId);
 * } finally {
 *     ProgressContext.clear();
 * }
 * }</pre>
 *
 * <p>Usage pattern (tool implementation side):
 *
 * <pre>{@code
 * Consumer<String> progress = ProgressContext.get();
 * for (int i = 0; i < chunks.size(); i++) {
 *     progress.accept("Processing " + (i + 1) + " of " + chunks.size() + "...");
 *     // ... do work
 * }
 * }</pre>
 *
 * <p><strong>Threading requirement:</strong> this only works when the tool runs on the
 * <em>same</em> thread as the caller. Never wrap the tool call in {@code
 * CompletableFuture.supplyAsync()} when a progress sink is set — the new thread would see an empty
 * ThreadLocal. Spring's {@code StreamingResponseBody} already runs on a dedicated async thread, so
 * blocking there is safe and correct.
 *
 * <p>The MCP HTTP path ({@code POST /mcp tools/call}) never sets this context; tool implementations
 * receive a no-op from {@link #get()} and execute normally.
 */
public final class ProgressContext {

  private static final ThreadLocal<Consumer<String>> SINK = new ThreadLocal<>();

  private ProgressContext() {}

  /**
   * Binds a progress consumer to the current thread.
   *
   * @param sink called with a human-readable progress message each time the tool wants to notify
   *     the client; must be non-null
   */
  public static void set(final Consumer<String> sink) {
    SINK.set(sink);
  }

  /**
   * Returns {@code true} if a progress consumer has been explicitly bound to the current thread
   * (i.e. the Ollama streaming path is active). Returns {@code false} on the MCP HTTP path.
   *
   * @return {@code true} if a real progress sink is set on the current thread
   */
  public static boolean isSet() {
    return SINK.get() != null;
  }

  /**
   * Returns the progress consumer bound to the current thread, or a no-op if none has been set
   * (e.g. on the MCP HTTP path where no streaming client is present).
   *
   * @return the thread-local progress consumer, or a no-op consumer if none is set
   */
  public static Consumer<String> get() {
    final Consumer<String> s = SINK.get();
    return s != null ? s : msg -> {};
  }

  /**
   * Removes the progress consumer from the current thread. <strong>Must</strong> be called in a
   * {@code finally} block to prevent leaking the reference to the output stream after the response
   * has been committed.
   */
  public static void clear() {
    SINK.remove();
  }
}
