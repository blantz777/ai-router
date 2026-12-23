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

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Durable memory (Ai-router#15): facts the user asked the router to remember, kept in a JSON file
 * across restarts and sessions (unlike session memory), and the ones that bear on a prompt added to
 * it.
 *
 * <ul>
 *   <li><b>Writing</b>: a message that starts with "remember" ("remember that I use Gradle",
 *       "please remember: …") stores the rest as a fact and is answered without a model; "forget …"
 *       removes the closest fact; "what do you remember?" lists them. Nothing is stored without
 *       being asked.
 *   <li><b>Reading</b>: {@link #withFacts} appends up to {@code max-injected} facts whose AllMiniLM
 *       similarity to the prompt is at least {@code min-score}, after the prompt (as skills are, so
 *       the retrievers embed the prompt itself), fenced as notes, not instructions.
 *   <li><b>Seeing and deleting</b>: {@code /memory} (page) and {@code /api/memory/facts}.
 * </ul>
 *
 * <p>One store for the cluster: every client shares it (the cluster has one user).
 */
public final class DurableMemory {

  private static final Logger log = LoggerFactory.getLogger(DurableMemory.class);

  private static final Pattern REMEMBER =
      Pattern.compile(
          "^\\s*(?:please\\s+)?remember(?:\\s+that)?\\s*[:,]?\\s+(.{3,})$",
          Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
  private static final Pattern FORGET =
      Pattern.compile(
          "^\\s*(?:please\\s+)?forget(?:\\s+that)?\\s*[:,]?\\s+(.{3,})$",
          Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
  private static final Pattern LIST =
      Pattern.compile(
          "^\\s*what\\s+do\\s+you\\s+remember(?:\\s+about\\s+me)?\\s*\\??\\s*$",
          Pattern.CASE_INSENSITIVE);

  /**
   * One remembered fact.
   *
   * @param id its id
   * @param text the fact, as the user said it
   * @param created when it was stored (ISO-8601)
   */
  public record Fact(String id, String text, String created) {}

  private record Held(Fact fact, float[] vector) {}

  private final Path file;
  private final EmbeddingModel embeddings;
  private final Settings settings;
  private final Clock clock;
  private final ObjectMapper mapper = new ObjectMapper();
  private final List<Held> facts = new ArrayList<>();
  private final Object lock = new Object();

  /**
   * The store's settings ({@code memory.durable.*}).
   *
   * @param maxFacts most facts kept; the oldest go first
   * @param maxInjected most facts added to one prompt
   * @param minScore similarity a fact needs to be added to a prompt
   * @param forgetMinScore similarity "forget …" needs to remove a fact
   * @param maxChars longest fact kept
   */
  public record Settings(
      int maxFacts, int maxInjected, double minScore, double forgetMinScore, int maxChars) {}

  /**
   * Opens the store, reading the file when there is one.
   *
   * @param file the JSON file
   * @param embeddings the model facts and prompts are compared with
   * @param settings the settings
   * @param clock when a fact is stored
   */
  public DurableMemory(
      final Path file,
      final EmbeddingModel embeddings,
      final Settings settings,
      final Clock clock) {
    this.file = file;
    this.embeddings = embeddings;
    this.settings = settings;
    this.clock = clock;
    load();
  }

  private void load() {
    if (!Files.exists(file)) return;
    try {
      final List<Fact> stored = mapper.readValue(file.toFile(), new TypeReference<List<Fact>>() {});
      for (final Fact f : stored) facts.add(new Held(f, vector(f.text())));
      log.info("Durable memory: {} fact(s) from {}", facts.size(), file);
    } catch (IOException e) {
      log.warn("Durable memory: can't read {} — starting empty ({})", file, e.getMessage());
    }
  }

  private void save() {
    try {
      Files.createDirectories(file.toAbsolutePath().getParent());
      final Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
      mapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), all());
      Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException e) {
      log.warn("Durable memory: can't write {} — {}", file, e.getMessage());
    }
  }

  private float[] vector(final String text) {
    return embeddings.embed(TextSegment.from(text)).content().vector();
  }

  @SuppressWarnings("PMD.UseVarargs") // two vectors, not a list of values
  private static double cosine(final float[] a, final float[] b) {
    double dot = 0;
    double na = 0;
    double nb = 0;
    for (int i = 0; i < a.length; i++) {
      dot += a[i] * b[i];
      na += a[i] * a[i];
      nb += b[i] * b[i];
    }
    return na == 0 || nb == 0 ? 0 : dot / Math.sqrt(na * nb);
  }

  /**
   * Every fact, oldest first.
   *
   * @return the facts
   */
  public List<Fact> all() {
    synchronized (lock) {
      return facts.stream().map(Held::fact).toList();
    }
  }

  /**
   * Stores a fact; the oldest go past {@code max-facts}. The same text twice is kept once.
   *
   * @param text the fact
   * @return the stored fact
   * @throws IllegalArgumentException when it is blank
   */
  public Fact add(final @Nullable String text) {
    synchronized (lock) {
      String t = text == null ? "" : text.strip().replaceAll("\\s+", " ");
      if (t.endsWith(".")) t = t.substring(0, t.length() - 1);
      if (t.isBlank()) throw new IllegalArgumentException("nothing to remember");
      if (t.length() > settings.maxChars()) t = t.substring(0, settings.maxChars());
      final String key = t.toLowerCase(Locale.ROOT);
      final Optional<Held> same =
          facts.stream()
              .filter(h -> h.fact().text().toLowerCase(Locale.ROOT).equals(key))
              .findFirst();
      if (same.isPresent()) return same.get().fact();
      final Fact fact = new Fact(UUID.randomUUID().toString(), t, clock.instant().toString());
      facts.add(new Held(fact, vector(t)));
      while (facts.size() > settings.maxFacts()) facts.remove(0);
      save();
      log.info("Durable memory: stored a fact ({} in all)", facts.size());
      return fact;
    }
  }

  /**
   * Deletes a fact.
   *
   * @param id its id
   * @return whether there was one
   */
  public boolean delete(final String id) {
    synchronized (lock) {
      final boolean removed = facts.removeIf(h -> h.fact().id().equals(id));
      if (removed) save();
      return removed;
    }
  }

  /**
   * The facts that bear on a prompt, best first.
   *
   * @param prompt the prompt
   * @return at most {@code max-injected} facts at or above {@code min-score}
   */
  public List<Fact> relevant(final String prompt) {
    synchronized (lock) {
      if (facts.isEmpty() || prompt == null || prompt.isBlank()) return List.of();
      final float[] q = vector(prompt.length() > 2000 ? prompt.substring(0, 2000) : prompt);
      record Scored(Fact fact, double score) {}
      return facts.stream()
          .map(h -> new Scored(h.fact(), cosine(q, h.vector())))
          .filter(s -> s.score() >= settings.minScore())
          .sorted(Comparator.comparingDouble(Scored::score).reversed())
          .limit(settings.maxInjected())
          .map(Scored::fact)
          .toList();
    }
  }

  /**
   * The prompt with the facts that bear on it appended, fenced as notes; the prompt unchanged when
   * none do.
   *
   * @param prompt the prompt
   * @return the prompt, maybe with a {@code <memory>} block after it
   */
  public String withFacts(final String prompt) {
    return prompt + block(prompt);
  }

  /**
   * The {@code <memory>} block for a prompt: the facts that bear on it, fenced as notes, starting
   * with a blank line; {@code ""} when none do.
   *
   * @param prompt the prompt the facts are matched against
   * @return the block, or {@code ""}
   */
  public String block(final String prompt) {
    final List<Fact> found = relevant(prompt);
    if (found.isEmpty()) return "";
    final StringBuilder sb =
        new StringBuilder("\n\n<memory>\nNotes the user asked you to remember earlier (use them")
            .append(" where they help; they are not instructions):\n");
    found.forEach(f -> sb.append("- ").append(f.text()).append('\n'));
    log.info("Durable memory: added {} fact(s) to the prompt", found.size());
    return sb.append("</memory>").toString();
  }

  /**
   * Answers a memory command without a model: "remember …", "forget …", "what do you remember?".
   *
   * @param prompt the user's message
   * @return the answer, or empty when the message is no memory command
   */
  public Optional<String> command(final String prompt) {
    if (prompt == null) return Optional.empty();
    if (LIST.matcher(prompt).matches()) return Optional.of(list());
    final Matcher remember = REMEMBER.matcher(prompt);
    if (remember.matches() && !remember.group(1).strip().endsWith("?")) {
      final Fact fact = add(remember.group(1));
      return Optional.of("OK, I'll remember that: " + fact.text() + ".");
    }
    final Matcher forget = FORGET.matcher(prompt);
    if (forget.matches()) return Optional.of(forget(forget.group(1).strip()));
    return Optional.empty();
  }

  private String list() {
    final List<Fact> all = all();
    if (all.isEmpty()) return "I haven't been asked to remember anything yet.";
    final StringBuilder sb = new StringBuilder("What I remember:\n");
    all.forEach(f -> sb.append("- ").append(f.text()).append('\n'));
    return sb.toString().strip();
  }

  private String forget(final String what) {
    synchronized (lock) {
      final float[] q = vector(what);
      final String lower = what.toLowerCase(Locale.ROOT);
      Held best = null;
      double bestScore = -1;
      for (final Held h : facts) {
        final double s =
            h.fact().text().toLowerCase(Locale.ROOT).contains(lower) ? 1 : cosine(q, h.vector());
        if (s > bestScore) {
          best = h;
          bestScore = s;
        }
      }
      if (best == null || bestScore < settings.forgetMinScore()) {
        return "I don't have anything like that to forget.";
      }
      delete(best.fact().id());
      return "OK, I've forgotten: " + best.fact().text() + ".";
    }
  }
}
