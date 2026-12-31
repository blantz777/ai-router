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
package net.blantz.airouter.jobs;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.scheduling.support.CronExpression;

/**
 * One job in {@code jobs.yaml} (cluster-build#9).
 *
 * @param name a unique name ({@code [a-z0-9-]+})
 * @param kind what it runs
 * @param cron when, as a Spring cron expression (six fields)
 * @param zone the cron's time zone
 * @param enabled whether it runs on its schedule ({@code run now} still works)
 * @param catchUp whether a run missed while the router was down runs once at startup
 * @param role the model for a prompt job: {@code brainiac} or {@code fast}
 * @param system the prompt job's system message (optional)
 * @param prompt the prompt job's instructions
 * @param inputs what is fetched before the prompt and handed to the model as data
 * @param tools the tools the model may call (read-only ones; empty: none)
 * @param issue the issue the job reports to, or {@code null}
 * @param comment when the job comments on its issue
 * @param attention a {@code RESULT:} value that also labels the issue {@code needs-you}, or blank
 */
public record JobSpec(
    String name,
    Kind kind,
    String cron,
    ZoneId zone,
    boolean enabled,
    boolean catchUp,
    String role,
    String system,
    String prompt,
    List<Input> inputs,
    List<String> tools,
    @Nullable IssueRef issue,
    Comment comment,
    String attention) {

  /** What a job runs. */
  public enum Kind {
    /** A prompt to a model, after its inputs are fetched, with the tools it names. */
    PROMPT,
    /** The morning briefing ({@link BriefingJob}), built and mailed. */
    BRIEFING
  }

  /** When a job comments on its issue. */
  public enum Comment {
    /** When its {@code RESULT:} line (else its whole answer) differs from the last comment's. */
    CHANGE,
    /** After every run. */
    ALWAYS,
    /** Never (the issue only ends the job). */
    NEVER
  }

  /**
   * One input fetched before the prompt.
   *
   * @param type {@code http} (a plain GET, e.g. a service's version endpoint on this network),
   *     {@code fetch} (a web page's readable text, {@code fetch_page}'s rules) or {@code search} (a
   *     web search, {@code web_search})
   * @param value the URL or the query
   * @param limit the most characters of it the model is given ({@code limit:} beside the input; 0:
   *     the default, {@link PromptJobRunner#MAX_INPUT_CHARS})
   */
  public record Input(String type, String value, int limit) {

    /** The smallest and the largest {@code limit} an input may name. */
    static final int MIN_LIMIT = 1_000;

    static final int MAX_LIMIT = 60_000;

    /**
     * An input with the default limit.
     *
     * @param type its type
     * @param value the URL or the query
     */
    public Input(final String type, final String value) {
      this(type, value, 0);
    }
  }

  /**
   * An issue on Forgejo.
   *
   * @param owner the owner (organization)
   * @param repo the repo
   * @param number the issue number
   */
  public record IssueRef(String owner, String repo, int number) {
    private static final Pattern FORM = Pattern.compile("([\\w.-]+)/([\\w.-]+)#(\\d+)");

    /**
     * Reads {@code owner/repo#number}.
     *
     * @param text the reference
     * @return it
     * @throws IllegalArgumentException if it isn't one
     */
    public static IssueRef parse(final String text) {
      final Matcher m = FORM.matcher(text.strip());
      if (!m.matches()) {
        throw new IllegalArgumentException("issue '" + text + "' is not owner/repo#number");
      }
      return new IssueRef(m.group(1), m.group(2), Integer.parseInt(m.group(3)));
    }

    @Override
    public String toString() {
      return owner + "/" + repo + "#" + number;
    }
  }

  private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9-]*");
  private static final List<String> INPUT_TYPES = List.of("http", "fetch", "search");

  /**
   * Reads one entry of {@code jobs.yaml}.
   *
   * @param entry the YAML map
   * @param resolve resolves {@code ${...}} placeholders in strings (the router's settings)
   * @param defaultZone the zone when the entry names none
   * @return the job
   * @throws IllegalArgumentException if the entry is invalid
   */
  static JobSpec from(
      final Map<?, ?> entry, final UnaryOperator<String> resolve, final ZoneId defaultZone) {
    final String name = text(entry, "name", resolve);
    if (name.isEmpty() || !NAME.matcher(name).matches()) {
      throw new IllegalArgumentException("job name '" + name + "' must match [a-z0-9-]+");
    }
    final Kind kind =
        Kind.valueOf(orDefault(text(entry, "kind", resolve), "prompt").toUpperCase(Locale.ROOT));
    final String cron = text(entry, "schedule", resolve);
    if (!CronExpression.isValidExpression(cron)) {
      throw new IllegalArgumentException(
          name + ": schedule '" + cron + "' is not a cron expression");
    }
    final String zoneText = text(entry, "zone", resolve);
    final ZoneId zone = zoneText.isEmpty() ? defaultZone : ZoneId.of(zoneText);
    final String role = orDefault(text(entry, "role", resolve), "brainiac");
    if (!"brainiac".equals(role) && !"fast".equals(role)) {
      throw new IllegalArgumentException(name + ": role must be brainiac or fast");
    }
    final String prompt = text(entry, "prompt", resolve);
    if (kind == Kind.PROMPT && prompt.isEmpty()) {
      throw new IllegalArgumentException(name + ": a prompt job needs a prompt");
    }
    final List<Input> inputs = new ArrayList<>();
    if (entry.get("inputs") instanceof List<?> list) {
      for (final Object o : list) {
        inputs.add(input(name, o, resolve));
      }
    }
    final List<String> tools = new ArrayList<>();
    if (entry.get("tools") instanceof List<?> list) {
      list.forEach(t -> tools.add(String.valueOf(t)));
    }
    final String issueText = text(entry, "issue", resolve);
    final IssueRef issue = issueText.isEmpty() ? null : IssueRef.parse(issueText);
    final Comment comment =
        Comment.valueOf(
            orDefault(text(entry, "comment", resolve), "change").toUpperCase(Locale.ROOT));
    return new JobSpec(
        name,
        kind,
        cron,
        zone,
        flag(entry, "enabled", true),
        flag(entry, "catch-up", false),
        role,
        text(entry, "system", resolve),
        prompt,
        List.copyOf(inputs),
        List.copyOf(tools),
        issue,
        comment,
        text(entry, "attention", resolve));
  }

  // One input: a 'type: value' pair, and beside it an optional 'limit: characters'.
  private static Input input(
      final String name, final Object entry, final UnaryOperator<String> resolve) {
    if (!(entry instanceof Map<?, ?> given)) {
      throw new IllegalArgumentException(name + ": each input is one 'type: value' pair");
    }
    final Map<Object, Object> m = new java.util.LinkedHashMap<>(given);
    final Object limitText = m.remove("limit");
    if (m.size() != 1) {
      throw new IllegalArgumentException(name + ": each input is one 'type: value' pair");
    }
    final Map.Entry<?, ?> e = m.entrySet().iterator().next();
    final String type = String.valueOf(e.getKey());
    if (!INPUT_TYPES.contains(type)) {
      throw new IllegalArgumentException(
          name + ": input type '" + type + "' is not one of " + INPUT_TYPES);
    }
    int limit = 0;
    if (limitText != null) {
      try {
        limit = Integer.parseInt(String.valueOf(limitText).strip());
      } catch (NumberFormatException ex) {
        limit = -1;
      }
      if (limit < Input.MIN_LIMIT || limit > Input.MAX_LIMIT) {
        throw new IllegalArgumentException(
            name
                + ": an input's limit '"
                + limitText
                + "' must be a number from "
                + Input.MIN_LIMIT
                + " to "
                + Input.MAX_LIMIT);
      }
    }
    return new Input(type, resolve.apply(String.valueOf(e.getValue())), limit);
  }

  private static String text(
      final Map<?, ?> entry, final String key, final UnaryOperator<String> resolve) {
    final Object v = entry.get(key);
    return v == null ? "" : resolve.apply(String.valueOf(v)).strip();
  }

  private static String orDefault(final String value, final String fallback) {
    return value.isEmpty() ? fallback : value;
  }

  private static boolean flag(final Map<?, ?> entry, final String key, final boolean fallback) {
    final Object v = entry.get(key);
    return v == null ? fallback : Boolean.parseBoolean(String.valueOf(v));
  }
}
