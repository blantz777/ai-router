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
package net.blantz.airouter.code;

import java.util.Optional;
import java.util.regex.Pattern;
import net.blantz.airouter.config.SessionScope;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/**
 * The project (repo) a chat request works in, by session, while the request runs. Spock sends it as
 * OpenAI {@code metadata.project}; {@link CodeContextRetriever} then searches only that repo's
 * code. The retriever learns the session from the query's chat memory id ({@link SessionScope}).
 */
@Component
public class ProjectScope extends SessionScope<String> {

  private static final Pattern REPO = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,99}");

  /** Creates an empty scope. */
  public ProjectScope() {
    super();
  }

  /**
   * Scopes a session to a repo until {@link #clear}. A blank or malformed name scopes nothing.
   *
   * @param sessionId the session id
   * @param repo the repo name from the request, or {@code null}
   * @return whether a scope was set (the caller clears it when the request ends)
   */
  public boolean set(final String sessionId, final @Nullable String repo) {
    if (repo == null || !REPO.matcher(repo.strip()).matches()) return false;
    return hold(sessionId, repo.strip());
  }

  /**
   * The repo a chat memory id's session is scoped to.
   *
   * @param memoryId the agent's chat memory id: the session id, maybe with a {@code :suffix}
   * @return the repo, or empty when the session has no scope
   */
  public Optional<String> repoFor(final Object memoryId) {
    return valueFor(memoryId);
  }
}
