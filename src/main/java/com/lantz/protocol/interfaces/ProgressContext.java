package com.lantz.protocol.interfaces;

import java.util.function.Consumer;

/**
 * Thread-local progress sink for long-running MCP tool calls.
 *
 * <p>The streaming path (e.g. {@link com.lantz.protocol.ollama.OllamaService}) sets a
 * consumer here before calling {@code McpToolProvider.dispatchToolCall()}.  Tool
 * implementations (e.g. {@code ClusterTools.reviewDirectory()}) call {@link #get()} and
 * pass progress strings to it so the client sees per-chunk status messages while waiting
 * for a multi-minute operation to complete.</p>
 *
 * <p>Usage pattern (calling side):</p>
 * <pre>{@code
 * ProgressContext.set(msg -> writeNdjsonChunk(out, msg));
 * try {
 *     mcpTools.dispatchToolCall(toolName, args, sessionId);
 * } finally {
 *     ProgressContext.clear();
 * }
 * }</pre>
 *
 * <p>Usage pattern (tool implementation side):</p>
 * <pre>{@code
 * Consumer<String> progress = ProgressContext.get();
 * for (int i = 0; i < chunks.size(); i++) {
 *     progress.accept("Processing " + (i + 1) + " of " + chunks.size() + "...");
 *     // ... do work
 * }
 * }</pre>
 *
 * <p><strong>Threading requirement:</strong> this only works when the tool runs on the
 * <em>same</em> thread as the caller.  Never wrap the tool call in
 * {@code CompletableFuture.supplyAsync()} when a progress sink is set — the new thread
 * would see an empty ThreadLocal.  Spring's {@code StreamingResponseBody} already runs on
 * a dedicated async thread, so blocking there is safe and correct.</p>
 *
 * <p>The MCP HTTP path ({@code POST /mcp tools/call}) never sets this context; tool
 * implementations receive a no-op from {@link #get()} and execute normally.</p>
 */
public final class ProgressContext {

    private static final ThreadLocal<Consumer<String>> SINK = new ThreadLocal<>();

    private ProgressContext() {}

    /**
     * Binds a progress consumer to the current thread.
     *
     * @param sink called with a human-readable progress message each time the tool
     *             wants to notify the client; must be non-null
     */
    public static void set(Consumer<String> sink) {
        SINK.set(sink);
    }

    /**
     * Returns the progress consumer bound to the current thread, or a no-op if none
     * has been set (e.g. on the MCP HTTP path where no streaming client is present).
     *
     * @return the thread-local progress consumer, or a no-op consumer if none is set
     */
    public static Consumer<String> get() {
        Consumer<String> s = SINK.get();
        return s != null ? s : msg -> {};
    }

    /**
     * Removes the progress consumer from the current thread.
     * <strong>Must</strong> be called in a {@code finally} block to prevent leaking
     * the reference to the output stream after the response has been committed.
     */
    public static void clear() {
        SINK.remove();
    }
}
