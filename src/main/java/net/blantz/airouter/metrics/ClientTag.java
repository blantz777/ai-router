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
package net.blantz.airouter.metrics;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Locale;
import org.jspecify.annotations.NonNull;
import org.springframework.core.task.TaskDecorator;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Which client sent the request being answered, coarsely, from its {@code User-Agent}: the {@code
 * client} tag of {@code router.chat.*}. The protocol library hands the router a request without its
 * headers, and a streamed answer runs on another thread, so the {@link Filter} holds the client in
 * an inheritable thread-local: the virtual threads frontend-protocols starts for a stream inherit
 * it, and {@link #decorator()} carries it into Spring's task executor (Ollama's NDJSON streams).
 */
public final class ClientTag {

  /** No User-Agent, or not a request thread (a scheduled job). */
  public static final String NONE = "none";

  private static final InheritableThreadLocal<String> CURRENT = new InheritableThreadLocal<>();

  private ClientTag() {}

  /**
   * The client of the request this thread works for.
   *
   * @return its tag, {@value #NONE} when unknown
   */
  public static String current() {
    final String c = CURRENT.get();
    return c == null ? NONE : c;
  }

  /**
   * Runs work as a given client's (tests, and the task decorator).
   *
   * @param client the client tag, or {@code null}
   * @param work what to run
   */
  public static void runAs(final String client, final Runnable work) {
    final String before = CURRENT.get();
    set(client);
    try {
      work.run();
    } finally {
      set(before);
    }
  }

  private static void set(final String client) {
    if (client == null) CURRENT.remove();
    else CURRENT.set(client);
  }

  /**
   * The tag for a {@code User-Agent}: {@code claude-code}, {@code gemini-cli}, {@code java} (Spock,
   * mealie-helper, git-agent: Java's HTTP client), {@code ollama} (Ollama's own clients), {@code
   * python}, {@code curl}, {@code browser}, {@code other}, or {@value #NONE}.
   *
   * @param userAgent the header, or {@code null}
   * @return the tag
   */
  public static String classify(final String userAgent) {
    if (userAgent == null || userAgent.isBlank()) return NONE;
    final String ua = userAgent.toLowerCase(Locale.ROOT);
    if (ua.contains("claude-cli") || ua.contains("claude-code")) return "claude-code";
    if (ua.contains("geminicli") || ua.contains("gemini-cli")) return "gemini-cli";
    if (ua.contains("java")) return "java";
    if (ua.contains("ollama")) return "ollama";
    if (ua.contains("python")) return "python";
    if (ua.startsWith("curl")) return "curl";
    if (ua.startsWith("mozilla")) return "browser";
    return "other";
  }

  /**
   * Carries the submitting thread's client into a task (Spring's task executor runs Ollama's NDJSON
   * streams on pooled threads, which would otherwise keep whatever they inherited when created).
   *
   * @return the decorator
   */
  public static TaskDecorator decorator() {
    return task -> {
      final String client = CURRENT.get();
      return () -> runAs(client, task);
    };
  }

  /** Holds the client while a request runs. */
  public static final class Filter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(
        final @NonNull HttpServletRequest request,
        final @NonNull HttpServletResponse response,
        final @NonNull FilterChain chain)
        throws ServletException, IOException {
      final String before = CURRENT.get();
      set(classify(request.getHeader("User-Agent")));
      try {
        chain.doFilter(request, response);
      } finally {
        set(before);
      }
    }
  }
}
