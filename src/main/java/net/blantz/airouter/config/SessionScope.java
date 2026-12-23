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

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A value a chat request sets for its session while it runs ({@code ProjectScope}'s repo, {@code
 * RagScope}'s sources), read by retrievers through the query's chat memory id: the session id, or
 * {@code <session>:<suffix>} for agents with their own memory (the critics). Counted per request,
 * so a request of the session that ends first doesn't clear another's (Ai-router#18).
 *
 * @param <T> the scoped value
 */
public class SessionScope<T> {

  /** A session's value and how many of its requests are running with it. */
  private record Held<T>(T value, int requests) {}

  private final Map<String, Held<T>> bySession = new ConcurrentHashMap<>();

  /** Creates an empty scope. */
  protected SessionScope() {}

  /**
   * Holds a value for a session until {@link #clear}.
   *
   * @param sessionId the session id ({@code null} holds nothing)
   * @param value the value, already checked
   * @return whether it was held (the caller clears it when the request ends)
   */
  protected boolean hold(final String sessionId, final T value) {
    if (sessionId == null) return false;
    bySession.merge(
        sessionId, new Held<>(value, 1), (old, add) -> new Held<>(add.value(), old.requests() + 1));
    return true;
  }

  /**
   * Ends one request's hold on a session's value; the value goes with the last.
   *
   * @param sessionId the session id
   */
  public void clear(final String sessionId) {
    if (sessionId != null) {
      bySession.computeIfPresent(
          sessionId,
          (k, old) -> old.requests() <= 1 ? null : new Held<>(old.value(), old.requests() - 1));
    }
  }

  /**
   * The value a chat memory id's session holds.
   *
   * @param memoryId the agent's chat memory id: the session id, maybe with a {@code :suffix}
   * @return the value, or empty when the session holds none
   */
  protected Optional<T> valueFor(final Object memoryId) {
    if (memoryId == null) return Optional.empty();
    final String id = memoryId.toString();
    final Held<T> exact = bySession.get(id);
    if (exact != null) return Optional.of(exact.value());
    final int colon = id.lastIndexOf(':');
    return colon > 0
        ? Optional.ofNullable(bySession.get(id.substring(0, colon))).map(Held::value)
        : Optional.empty();
  }
}
