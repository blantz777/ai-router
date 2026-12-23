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
package net.blantz.airouter.rag;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;
import net.blantz.airouter.config.SessionScope;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/**
 * The knowledge-base sources a chat request searches, by session, while the request runs
 * (Ai-router#23). A client sends them as {@code metadata.rag_sources}: an array of source names or
 * one comma-separated string, each a top-level folder of ingest-watcher's staging area (the {@code
 * source} payload key, e.g. {@code baeldung}, {@code memory-alpha}). The knowledge-base retrievers
 * then search only those sources; without it they search all.
 */
@Component
public class RagScope extends SessionScope<Set<String>> {

  private static final Pattern SOURCE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,99}");

  /** Most sources one request may name. */
  static final int MAX_SOURCES = 50;

  /** Creates an empty scope. */
  public RagScope() {
    super();
  }

  /**
   * The source names in a {@code metadata.rag_sources} value; malformed names are left out.
   *
   * @param value an array of strings, a comma-separated string, or {@code null}
   * @return the names, in order, at most {@link #MAX_SOURCES}
   */
  public static Set<String> sourcesOf(final @Nullable JsonNode value) {
    final Set<String> out = new LinkedHashSet<>();
    if (value == null) return out;
    if (value.isTextual()) {
      for (final String name : value.asText().split(",")) {
        add(out, name);
      }
    } else if (value.isArray()) {
      for (final JsonNode item : value) {
        if (item.isTextual()) add(out, item.asText());
      }
    }
    return out;
  }

  private static void add(final Set<String> out, final String name) {
    final String n = name.strip();
    if (out.size() < MAX_SOURCES && SOURCE.matcher(n).matches()) out.add(n);
  }

  /**
   * Scopes a session to the sources a request names until {@link #clear}; none scopes nothing.
   *
   * @param sessionId the session id
   * @param value the request's {@code metadata.rag_sources}, or {@code null}
   * @return whether a scope was set (the caller clears it when the request ends)
   */
  public boolean set(final String sessionId, final @Nullable JsonNode value) {
    final Set<String> sources = sourcesOf(value);
    return !sources.isEmpty() && hold(sessionId, Set.copyOf(sources));
  }

  /**
   * The sources a chat memory id's session is scoped to.
   *
   * @param memoryId the agent's chat memory id: the session id, maybe with a {@code :suffix}
   * @return the sources, empty when the session searches all
   */
  public Set<String> sourcesFor(final Object memoryId) {
    return valueFor(memoryId).orElse(Set.of());
  }
}
