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

  /** A session's repo and how many of its requests are running with it. */
  private record Scope(String repo, int requests) {}

  private final Map<String, Scope> bySession = new ConcurrentHashMap<>();

  /**
   * Scopes a session to a repo until {@link #clear}. A blank or malformed name scopes nothing.
   *
   * @param sessionId the session id
   * @param repo the repo name from the request, or {@code null}
   * @return whether a scope was set (the caller clears it when the request ends)
   */
  public boolean set(final String sessionId, final String repo) {
    if (sessionId == null || repo == null || !REPO.matcher(repo.strip()).matches()) return false;
    // Counted, so a request of the session that ends first doesn't clear another's (Ai-router#18).
    bySession.merge(
        sessionId,
        new Scope(repo.strip(), 1),
        (old, add) -> new Scope(add.repo(), old.requests() + 1));
    return true;
  }

  /**
   * Ends one request's hold on a session's scope; the scope goes with the last.
   *
   * @param sessionId the session id
   */
  public void clear(final String sessionId) {
    if (sessionId != null) {
      bySession.computeIfPresent(
          sessionId,
          (k, old) -> old.requests() <= 1 ? null : new Scope(old.repo(), old.requests() - 1));
    }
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
    final Scope exact = bySession.get(id);
    if (exact != null) return Optional.of(exact.repo());
    final int colon = id.lastIndexOf(':');
    return colon > 0
        ? Optional.ofNullable(bySession.get(id.substring(0, colon))).map(Scope::repo)
        : Optional.empty();
  }
}
