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
package net.blantz.airouter.memory;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Holds at most one pending MCP tool call per session, awaiting an explicit user confirmation
 * before {@code KeywordToolDispatcher} executes it.
 *
 * <p>Used only by the auto-execute keyword-dispatch path for clients with no native tool-approval
 * step of their own — see {@code
 * net.blantz.airouter.tools.ClusterToolDefinition#requiresConfirmation()}. A background daemon
 * thread evicts pending calls left unconfirmed for longer than {@code
 * mcp.confirmation-timeout-minutes} (default: 10 minutes), so a stale "yes" reply from an unrelated
 * later conversation can never resurrect an old call; {@link #consume} also rejects an expired
 * entry even before the next sweep runs.
 *
 * <p>All operations are thread-safe via {@link ConcurrentHashMap}.
 */
@Component
public class PendingToolCallStore {

  /**
   * One tool call awaiting confirmation, with the arguments already built from the prompt.
   *
   * @param toolName the MCP tool to run once the user confirms
   * @param args the arguments already built from the prompt
   * @param createdAt when the call was parked, used to expire unconfirmed entries
   */
  public record PendingCall(String toolName, ObjectNode args, Instant createdAt) {}

  private final Map<String, PendingCall> store = new ConcurrentHashMap<>();
  private final long timeoutMinutes;

  /**
   * Creates the store and starts the background eviction scheduler.
   *
   * @param timeoutMinutes how long an unconfirmed call stays pending (property: {@code
   *     mcp.confirmation-timeout-minutes}, default: {@code 10})
   */
  public PendingToolCallStore(
      @Value("${mcp.confirmation-timeout-minutes:10}") final long timeoutMinutes) {
    this.timeoutMinutes = timeoutMinutes;
    final ScheduledExecutorService evictionScheduler =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              final Thread t = new Thread(r, "pending-tool-call-eviction");
              t.setDaemon(true);
              return t;
            });
    // Fire-and-forget: runs until the daemon scheduler stops; evictExpired never throws out.
    final ScheduledFuture<?> unused =
        evictionScheduler.scheduleAtFixedRate(this::evictExpired, 1, 1, TimeUnit.MINUTES);
  }

  /**
   * Stores a pending call for the session, replacing any earlier one that was never resolved.
   *
   * @param sid the session id
   * @param toolName the matched MCP tool name
   * @param args the arguments already built from the prompt that triggered the match
   */
  public void put(final String sid, final String toolName, final ObjectNode args) {
    store.put(sid, new PendingCall(toolName, args, Instant.now()));
  }

  /**
   * Removes and returns the pending call for the session, if one exists and hasn't expired.
   *
   * @param sid the session id
   * @return the pending call, or {@link Optional#empty()} if none exists or it expired
   */
  public Optional<PendingCall> consume(final String sid) {
    final PendingCall call = store.remove(sid);
    if (call == null || isExpired(call)) return Optional.empty();
    return Optional.of(call);
  }

  /**
   * Returns whether {@code sid} has an unexpired pending call, without consuming it.
   *
   * @param sid the session id
   * @return {@code true} when a call is waiting for this session's confirmation
   */
  public boolean hasPending(final String sid) {
    final PendingCall call = store.get(sid);
    return call != null && !isExpired(call);
  }

  private boolean isExpired(final PendingCall call) {
    return call.createdAt().isBefore(Instant.now().minusSeconds(timeoutMinutes * 60));
  }

  private void evictExpired() {
    store.entrySet().removeIf(e -> isExpired(e.getValue()));
  }
}
