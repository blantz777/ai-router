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

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * {@code jobs.yaml} (cluster-build#9): the jobs, read at startup and on reload, and rewritten by
 * the router only to retire a job whose issue was closed.
 *
 * <p>The file is {@code jobs:} followed by a list of entries ({@link JobSpec#from}). When it is
 * missing, the bundled {@code jobs/jobs.yaml} is copied there first, so the router can edit its own
 * copy. Retiring cuts the entry's lines (and the comment lines just above it) out of the file as
 * text, so every other comment stays, and appends them to {@code jobs-retired.yaml} with the date
 * and the reason.
 */
final class JobFile {

  private static final Logger log = LoggerFactory.getLogger(JobFile.class);

  /** The bundled starting file. */
  static final String BUNDLED = "/jobs/jobs.yaml";

  /**
   * What reading the file gave.
   *
   * @param jobs the valid jobs
   * @param errors one line per invalid entry (left out)
   */
  record Loaded(List<JobSpec> jobs, List<String> errors) {}

  private final Path file;
  private final Path retired;

  JobFile(final Path file) {
    this.file = file;
    final String name = file.getFileName().toString();
    this.retired = file.resolveSibling(name.replaceFirst("(\\.ya?ml)?$", "-retired$1"));
  }

  Path path() {
    return file;
  }

  Path retiredPath() {
    return retired;
  }

  /**
   * Reads the jobs, copying the bundled file in first when there is none.
   *
   * @param resolve resolves {@code ${...}} placeholders
   * @param zone the default time zone
   * @return the jobs and any errors
   * @throws IOException if the file can't be read or written
   */
  Loaded load(final UnaryOperator<String> resolve, final ZoneId zone) throws IOException {
    if (!Files.exists(file)) {
      Files.createDirectories(file.toAbsolutePath().getParent());
      try (InputStream in = JobFile.class.getResourceAsStream(BUNDLED)) {
        if (in == null) throw new IOException("missing bundled " + BUNDLED);
        Files.copy(in, file);
      }
      log.info("Jobs: wrote the bundled jobs to {}", file);
    }
    final Object root =
        new Yaml(new SafeConstructor(new LoaderOptions()))
            .load(Files.readString(file, StandardCharsets.UTF_8));
    final List<JobSpec> jobs = new ArrayList<>();
    final List<String> errors = new ArrayList<>();
    final Set<String> names = new HashSet<>();
    if (root instanceof Map<?, ?> map && map.get("jobs") instanceof List<?> entries) {
      for (final Object e : entries) {
        try {
          if (!(e instanceof Map<?, ?> entry))
            throw new IllegalArgumentException("not a map: " + e);
          final JobSpec job = JobSpec.from(entry, resolve, zone);
          if (!names.add(job.name()))
            throw new IllegalArgumentException(job.name() + ": name used twice");
          jobs.add(job);
        } catch (RuntimeException ex) {
          errors.add(ex.getMessage());
        }
      }
    } else if (root != null) {
      errors.add("the file has no 'jobs:' list");
    }
    return new Loaded(List.copyOf(jobs), List.copyOf(errors));
  }

  /**
   * Removes a job's entry from the file and appends it to the retired file.
   *
   * @param name the job
   * @param why the reason, written above the entry in the retired file
   * @return whether the entry was found
   * @throws IOException if a file can't be written
   */
  boolean retire(final String name, final String why) throws IOException {
    final List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
    final Pattern start =
        Pattern.compile("^(\\s*)-\\s+name:\\s*[\"']?" + Pattern.quote(name) + "[\"']?\\s*(#.*)?$");
    int from = -1;
    String indent = "";
    for (int i = 0; i < lines.size(); i++) {
      final Matcher m = start.matcher(lines.get(i));
      if (m.matches()) {
        from = i;
        indent = m.group(1);
        break;
      }
    }
    if (from < 0) return false;
    int to = from + 1;
    while (to < lines.size() && !endsEntry(lines.get(to), indent)) to++;
    // Trailing blank or comment lines belong to whatever comes next.
    while (to > from + 1 && isBlankOrComment(lines.get(to - 1)) && to < lines.size()) to--;
    int head = from;
    while (head > 0 && lines.get(head - 1).startsWith(indent + "#")) head--;
    final List<String> entry = new ArrayList<>(lines.subList(head, to));
    final List<String> kept = new ArrayList<>(lines.subList(0, head));
    kept.addAll(lines.subList(to, lines.size()));

    if (!Files.exists(retired)) {
      Files.writeString(
          retired,
          "# Jobs the router retired from "
              + file.getFileName()
              + " (their issue was closed). Copy one back to run it again.\n",
          StandardCharsets.UTF_8);
    }
    final StringBuilder out = new StringBuilder("\n# ").append(why).append('\n');
    entry.forEach(l -> out.append(l).append('\n'));
    Files.writeString(retired, out, StandardCharsets.UTF_8, StandardOpenOption.APPEND);

    final Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
    Files.write(tmp, kept, StandardCharsets.UTF_8);
    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    return true;
  }

  // The next entry at the same indent, or a line indented less (a new top-level key).
  private static boolean endsEntry(final String line, final String indent) {
    if (line.isBlank() || line.strip().startsWith("#")) return false;
    if (line.startsWith(indent + "-")) return true;
    final int lead = line.length() - line.stripLeading().length();
    return lead <= indent.length() && !line.startsWith(indent + " ");
  }

  private static boolean isBlankOrComment(final String line) {
    return line.isBlank() || line.strip().startsWith("#");
  }
}
