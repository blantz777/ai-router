package com.lantz.airouter.code;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * The project (repo) a chat request works in, by session, while the request runs. Spock sends it as
 * OpenAI {@code metadata.project}; {@link CodeContextRetriever} then searches only that repo's
 * code. The retriever learns the session from the query's chat memory id, which is the session id,
 * or {@code <session>:<suffix>} for agents with their own memory (the critics).
 */
@Component
public class ProjectScope {

  private static final Pattern REPO = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,99}");

  private final Map<String, String> bySession = new ConcurrentHashMap<>();

  /**
   * Scopes a session to a repo until {@link #clear}. A blank or malformed name scopes nothing.
   *
   * @param sessionId the session id
   * @param repo the repo name from the request, or {@code null}
   * @return whether a scope was set (the caller clears it when the request ends)
   */
  public boolean set(final String sessionId, final String repo) {
    if (sessionId == null || repo == null || !REPO.matcher(repo.strip()).matches()) return false;
    bySession.put(sessionId, repo.strip());
    return true;
  }

  /**
   * Ends a session's scope.
   *
   * @param sessionId the session id
   */
  public void clear(final String sessionId) {
    if (sessionId != null) bySession.remove(sessionId);
  }

  /**
   * The repo a chat memory id's session is scoped to.
   *
   * @param memoryId the agent's chat memory id: the session id, maybe with a {@code :suffix}
   * @return the repo, or empty when the session has no scope
   */
  public Optional<String> repoFor(final Object memoryId) {
    if (memoryId == null) return Optional.empty();
    final String id = memoryId.toString();
    final String exact = bySession.get(id);
    if (exact != null) return Optional.of(exact);
    final int colon = id.lastIndexOf(':');
    return colon > 0
        ? Optional.ofNullable(bySession.get(id.substring(0, colon)))
        : Optional.empty();
  }
}
