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

import io.qdrant.client.grpc.JsonWithInt.Value;
import io.qdrant.client.grpc.Points.RetrievedPoint;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.blantz.rag.RagContract;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Keyword search over the code collection (cluster-build#26): BM25 over each chunk's {@code
 * repo/path — symbol} and code, with identifiers split into their words ({@code CodeIndexStore}
 * also counts as {@code code}, {@code index}, {@code store}). Step 1 measured it alone at docs MRR
 * 0.64, close to the vector search: questions that name a concept share words with the identifiers.
 *
 * <p>In memory: {@link #rebuild()} reads every chunk from the collection (a few thousand), and the
 * indexer calls it after a run that changed something. Searches use the last snapshot; before the
 * first, they find nothing.
 */
public class CodeKeywordIndex {

  private static final Logger log = LoggerFactory.getLogger(CodeKeywordIndex.class);

  private static final Pattern TOKEN = Pattern.compile("[A-Za-z][A-Za-z0-9_]*");
  private static final Pattern PART = Pattern.compile("[A-Z]?[a-z0-9]+|[A-Z]+(?![a-z])");
  private static final double K1 = 1.2;
  private static final double B = 0.75;

  /**
   * A keyword match.
   *
   * @param id the point id
   * @param score its BM25 score
   * @param payload the chunk's payload
   */
  public record Match(String id, double score, Map<String, Value> payload) {}

  private record Doc(
      String id,
      String repo,
      boolean test,
      Map<String, Integer> tf,
      int length,
      Map<String, Value> payload) {}

  private record Snapshot(List<Doc> docs, Map<String, Double> idf, double averageLength) {}

  private final CodeIndexStore store;
  private volatile @Nullable Snapshot snapshot;

  /**
   * Creates the index.
   *
   * @param store the collection it reads
   */
  public CodeKeywordIndex(final CodeIndexStore store) {
    this.store = store;
  }

  /**
   * Whether a snapshot has been built.
   *
   * @return {@code true} after the first {@link #rebuild()}
   */
  public boolean loaded() {
    return snapshot != null;
  }

  /**
   * The chunks in the snapshot.
   *
   * @return how many, 0 before the first build
   */
  public int size() {
    final Snapshot s = snapshot;
    return s == null ? 0 : s.docs().size();
  }

  /**
   * Reads every chunk from the collection and replaces the snapshot.
   *
   * @throws ExecutionException if Qdrant fails
   * @throws InterruptedException if interrupted
   */
  public void rebuild() throws ExecutionException, InterruptedException {
    final long started = System.nanoTime();
    final List<Doc> docs = new ArrayList<>();
    final Map<String, Integer> df = new HashMap<>();
    long total = 0;
    for (final RetrievedPoint point : store.chunks()) {
      final Map<String, Value> payload = point.getPayloadMap();
      final Map<String, Integer> tf = new HashMap<>();
      int length = 0;
      for (final String w : words(text(payload))) {
        tf.merge(w, 1, Integer::sum);
        length++;
      }
      for (final String w : tf.keySet()) df.merge(w, 1, Integer::sum);
      total += length;
      docs.add(
          new Doc(
              point.getId().getUuid(),
              string(payload, CodeIndexStore.REPO),
              payload.containsKey(CodeIndexStore.TEST)
                  && payload.get(CodeIndexStore.TEST).getBoolValue(),
              tf,
              length,
              payload));
    }
    final int n = docs.size();
    final Map<String, Double> idf = new HashMap<>(df.size());
    df.forEach((w, c) -> idf.put(w, Math.log(1 + (n - c + 0.5) / (c + 0.5))));
    snapshot = new Snapshot(docs, idf, n == 0 ? 1 : Math.max(1.0, (double) total / n));
    log.info(
        "Code search: keyword index of {} chunks built in {} ms",
        n,
        (System.nanoTime() - started) / 1_000_000);
  }

  /**
   * The chunks that best match a question's words.
   *
   * @param question what to look for
   * @param limit most matches
   * @param repo only this repo, or {@code null}
   * @param includeTests whether test chunks may match
   * @return matches with a positive score, best first
   */
  public List<Match> search(
      final String question,
      final int limit,
      final @Nullable String repo,
      final boolean includeTests) {
    final Snapshot s = snapshot;
    if (s == null || limit <= 0) return List.of();
    final List<String> terms = new ArrayList<>();
    for (final String w : new LinkedHashSet<>(words(question))) {
      if (s.idf().containsKey(w)) terms.add(w);
    }
    if (terms.isEmpty()) return List.of();
    final List<Match> matches = new ArrayList<>();
    for (final Doc doc : s.docs()) {
      if (repo != null && !repo.equals(doc.repo())) continue;
      if (!includeTests && doc.test()) continue;
      double score = 0;
      for (final String w : terms) {
        final Integer tf = doc.tf().get(w);
        if (tf == null) continue;
        score +=
            s.idf().getOrDefault(w, 0.0)
                * tf
                * (K1 + 1)
                / (tf + K1 * (1 - B + B * doc.length() / s.averageLength()));
      }
      if (score > 0) matches.add(new Match(doc.id(), score, doc.payload()));
    }
    matches.sort(Comparator.comparingDouble(Match::score).reversed());
    return matches.size() > limit ? List.copyOf(matches.subList(0, limit)) : matches;
  }

  /**
   * The text a chunk is matched on: {@code repo/path — symbol}, then the code (no summary, as in
   * step 1).
   *
   * @param payload the chunk's payload
   * @return the text
   */
  static String text(final Map<String, Value> payload) {
    return string(payload, CodeIndexStore.REPO)
        + "/"
        + string(payload, CodeIndexStore.PATH)
        + " — "
        + string(payload, CodeIndexStore.SYMBOL)
        + "\n"
        + string(payload, RagContract.TEXT_SEGMENT);
  }

  /**
   * A text's words: each identifier lower-cased, plus its parts when it has several (camel case,
   * underscores, digits), words of one letter left out.
   *
   * @param text the text
   * @return its words, in order, with repeats
   */
  static List<String> words(final String text) {
    final List<String> out = new ArrayList<>();
    final Matcher token = TOKEN.matcher(text);
    while (token.find()) {
      final String t = token.group();
      add(out, t.toLowerCase(Locale.ROOT));
      final List<String> parts = new ArrayList<>();
      final Matcher part = PART.matcher(t);
      while (part.find()) parts.add(part.group());
      if (parts.size() > 1) {
        for (final String p : parts) add(out, p.toLowerCase(Locale.ROOT));
      }
    }
    return out;
  }

  private static void add(final List<String> out, final String word) {
    if (word.length() > 1) out.add(word);
  }

  private static String string(final Map<String, Value> payload, final String key) {
    final Value v = payload.get(key);
    return v == null ? "" : v.getStringValue();
  }
}
