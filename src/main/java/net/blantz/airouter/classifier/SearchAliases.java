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
package net.blantz.airouter.classifier;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Adds the documents' own name for a subject to a knowledge-base query when the user's name for it
 * differs (Ai-router#28, vocabulary mismatch). The query keeps the user's words; the alias is
 * appended, so the vector search and the reranker see both.
 *
 * <p>Today one entry: a Java release ("Java 28", "Java version 28", "Java SE 28") also as "JDK 28",
 * what the InfoQ release articles say. Reranker scores against the JDK 28 articles (2026-11-29):
 * "Describe for me the changes in Java version 28" 0.269, with "(JDK 28)" appended 0.835; "What
 * were the major changes in Java 27?" 0.266, appended 0.767 (the bar is 0.7). A model rewrite
 * didn't fix this reliably (Ai-router {@code docs/followup-research}), and a question without
 * history gets no rewrite at all.
 */
public final class SearchAliases {

  // "Java 28", "Java version 28", "Java SE 28"; not "Java 8u202"'s update or "Java 2D".
  private static final Pattern JAVA_RELEASE =
      Pattern.compile(
          "\\bjava\\s+(?:se\\s+|version\\s+)?(\\d{1,2})\\b(?![.\\w])", Pattern.CASE_INSENSITIVE);

  private SearchAliases() {}

  /**
   * Returns the query with the documents' names for what it names appended, once each.
   *
   * @param query the knowledge-base query (may be {@code null})
   * @return the query plus {@code " (JDK n)"} for each Java release it names without that name; the
   *     query unchanged when it names none
   */
  public static @Nullable String expand(final @Nullable String query) {
    if (query == null || query.isBlank()) return query;
    final String lower = query.toLowerCase(Locale.ROOT);
    final Set<String> aliases = new LinkedHashSet<>();
    final Matcher m = JAVA_RELEASE.matcher(query);
    while (m.find()) {
      final String alias = "JDK " + m.group(1);
      if (!lower.contains(alias.toLowerCase(Locale.ROOT))) aliases.add(alias);
    }
    return aliases.isEmpty() ? query : query + " (" + String.join(", ", aliases) + ")";
  }
}
