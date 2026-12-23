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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Builds a repo's {@link CodeGraph} from its files alone, with no model (cluster-build#26): the
 * repo's own doc comments, packages and references.
 *
 * <ul>
 *   <li><b>Summary</b> of a file: the first paragraph of its main doc comment (a Java type's
 *       Javadoc, a Python module docstring, a JavaScript file's leading comment, a script's header
 *       comment). Every chunk of the file is embedded with it.
 *   <li><b>Layer</b>: a Java file's package below the repo's common package prefix ({@code code},
 *       {@code controller}); any other file's directory.
 *   <li><b>Uses</b>: Java types the file names (resolved by its imports, then its package, then a
 *       unique simple name); relative JavaScript imports; Python imports of the repo's modules. A
 *       test file's uses make it a test of those files instead.
 * </ul>
 */
final class LocalGraph {

  /** Longest summary kept. */
  static final int MAX_SUMMARY = 400;

  private static final Pattern JAVA_TYPE_DOC =
      Pattern.compile(
          "/\\*\\*((?:(?!\\*/).)*)\\*/\\s*(?:@[\\w.]+(?:\\([^)]*\\))?\\s*)*"
              + "(?:(?:public|protected|private|final|abstract|sealed|non-sealed|static|strictfp)\\s+)*"
              + "(?:class|interface|record|enum|@interface)\\s",
          Pattern.DOTALL);
  private static final Pattern JAVA_PACKAGE =
      Pattern.compile("^\\s*package\\s+([\\w.]+)\\s*;", Pattern.MULTILINE);
  private static final Pattern JAVA_IMPORT =
      Pattern.compile("^\\s*import\\s+(?:static\\s+)?([\\w.]+)\\s*;", Pattern.MULTILINE);
  private static final Pattern TYPE_NAME = Pattern.compile("\\b[A-Z][A-Za-z0-9_]*\\b");
  private static final Pattern PY_DOC =
      Pattern.compile("\\A(?:\\s*#[^\\n]*\\n)*\\s*[rRuU]?(\"\"\"|''')(.*?)\\1", Pattern.DOTALL);
  private static final Pattern PY_IMPORT =
      Pattern.compile(
          "^\\s*(?:from\\s+(\\.*[\\w.]*)\\s+import\\s+\\(?([\\w, ]+)|import\\s+([\\w.]+))",
          Pattern.MULTILINE);
  private static final Pattern JS_DOC =
      Pattern.compile("\\A\\s*(?:'use strict';?\\s*)?/\\*\\*?(.*?)\\*/", Pattern.DOTALL);
  private static final Pattern JS_LINE_DOC = Pattern.compile("\\A\\s*((?://[^\\n]*\\n)+)");
  private static final Pattern JS_IMPORT =
      Pattern.compile(
          "(?:\\bfrom\\s+|\\bimport\\s+|\\brequire\\s*\\(\\s*)['\"](\\.{1,2}/[^'\"]+)['\"]");
  private static final Pattern SH_DOC = Pattern.compile("\\A(?:#![^\\n]*\\n)?((?:#[^\\n]*\\n)+)");
  private static final Pattern INLINE_TAG = Pattern.compile("\\{@\\w+\\s+([^}]*)}");
  private static final Pattern HTML_TAG = Pattern.compile("</?[a-zA-Z][^>]*>");
  private static final String[] JS_EXTENSIONS = {
    "", ".js", ".jsx", ".ts", ".tsx", ".mjs", "/index.js", "/index.jsx", "/index.ts", "/index.tsx"
  };

  private LocalGraph() {}

  /**
   * Builds the graph.
   *
   * @param texts each indexed file's text, by repo-relative path
   * @return the graph
   */
  static CodeGraph build(final Map<String, String> texts) {
    final Map<String, String> javaPackage = new HashMap<>();
    final Map<String, List<String>> bySimpleName = new HashMap<>();
    final Map<String, String> byQualifiedName = new HashMap<>();
    for (final Map.Entry<String, String> e : texts.entrySet()) {
      if (!e.getKey().endsWith(".java")) continue;
      final String pkg = group(JAVA_PACKAGE.matcher(e.getValue()), 1);
      final String name = baseName(e.getKey());
      javaPackage.put(e.getKey(), pkg);
      bySimpleName.computeIfAbsent(name, k -> new ArrayList<>()).add(e.getKey());
      byQualifiedName.put(pkg.isEmpty() ? name : pkg + "." + name, e.getKey());
    }
    final String prefix = commonPackage(javaPackage);
    final Map<String, Set<String>> uses = new LinkedHashMap<>();
    final Map<String, String> summaries = new HashMap<>();
    final Map<String, String> layers = new HashMap<>();
    for (final Map.Entry<String, String> e : texts.entrySet()) {
      final String path = e.getKey();
      final String text = e.getValue();
      summaries.put(path, summary(path, text));
      layers.put(path, layer(path, javaPackage.get(path), prefix));
      final Set<String> targets =
          switch (extension(path)) {
            case "java" ->
                javaUses(
                    path,
                    text,
                    Objects.requireNonNull(javaPackage.get(path), "a java file"),
                    bySimpleName,
                    byQualifiedName);
            case "js", "jsx", "ts", "tsx", "mjs" -> jsUses(path, text, texts.keySet());
            case "py" -> pyUses(path, text, texts.keySet());
            default -> new HashSet<>();
          };
      targets.remove(path);
      uses.put(path, targets);
    }
    final Map<String, Set<String>> usedBy = new HashMap<>();
    final Map<String, Set<String>> testedBy = new HashMap<>();
    final Map<String, Set<String>> mainUses = new HashMap<>();
    for (final Map.Entry<String, Set<String>> e : uses.entrySet()) {
      final boolean test = CodeIndexer.isTest(e.getKey());
      for (final String to : e.getValue()) {
        if (test && !CodeIndexer.isTest(to)) {
          testedBy.computeIfAbsent(to, k -> new LinkedHashSet<>()).add(e.getKey());
        } else {
          mainUses.computeIfAbsent(e.getKey(), k -> new LinkedHashSet<>()).add(to);
          usedBy.computeIfAbsent(to, k -> new LinkedHashSet<>()).add(e.getKey());
        }
      }
    }
    final Map<String, CodeGraph.FileInfo> files = new HashMap<>();
    for (final String path : texts.keySet()) {
      files.put(
          path,
          new CodeGraph.FileInfo(
              Objects.requireNonNullElse(summaries.get(path), ""),
              Objects.requireNonNullElse(layers.get(path), ""),
              sorted(mainUses.get(path)),
              sorted(usedBy.get(path)),
              sorted(testedBy.get(path))));
    }
    return CodeGraph.local(files);
  }

  private static List<String> sorted(final @Nullable Set<String> paths) {
    if (paths == null) return List.of();
    final List<String> list = new ArrayList<>(paths);
    list.sort(null);
    return List.copyOf(list);
  }

  /**
   * A file's summary from its main doc comment, or empty.
   *
   * @param path the file's path
   * @param text its text
   * @return the summary
   */
  static String summary(final String path, final String text) {
    final String raw =
        switch (extension(path)) {
          case "java" -> group(JAVA_TYPE_DOC.matcher(text), 1);
          case "py" -> group(PY_DOC.matcher(text), 2);
          case "js", "jsx", "ts", "tsx", "mjs", "css" -> jsDoc(text);
          case "sh", "bash" -> group(SH_DOC.matcher(text), 1);
          default -> "";
        };
    return clean(raw);
  }

  private static String jsDoc(final String text) {
    final String block = group(JS_DOC.matcher(text), 1);
    return block.isEmpty() ? group(JS_LINE_DOC.matcher(text), 1) : block;
  }

  /** The comment's first paragraph as one line, without comment markers or markup. */
  static String clean(final String comment) {
    final StringBuilder out = new StringBuilder();
    for (final String line : comment.split("\n", -1)) {
      final String text = line.strip().replaceFirst("^(?:\\*|//+|#+)\\s?", "").strip();
      if (text.isEmpty() || text.startsWith("<p>") || text.startsWith("@")) {
        if (!out.isEmpty()) break;
        continue;
      }
      if (!out.isEmpty()) out.append(' ');
      out.append(text);
    }
    String s =
        INLINE_TAG.matcher(out).replaceAll(m -> Matcher.quoteReplacement(m.group(1).strip()));
    s = HTML_TAG.matcher(s).replaceAll("").replaceAll("\\s+", " ").strip();
    return s.length() > MAX_SUMMARY ? s.substring(0, MAX_SUMMARY - 1).stripTrailing() + "…" : s;
  }

  /** The package prefix every Java file shares, cut at a dot. */
  static String commonPackage(final Map<String, String> packages) {
    String prefix = null;
    for (final String pkg : packages.values()) {
      if (pkg.isEmpty()) continue;
      if (prefix == null) {
        prefix = pkg;
        continue;
      }
      while (!prefix.isEmpty() && !(pkg.equals(prefix) || pkg.startsWith(prefix + "."))) {
        final int dot = prefix.lastIndexOf('.');
        prefix = dot < 0 ? "" : prefix.substring(0, dot);
      }
    }
    return prefix == null ? "" : prefix;
  }

  /**
   * A file's layer.
   *
   * @param path the file's path
   * @param pkg its Java package, or {@code null}
   * @param prefix the repo's common package
   * @return the layer's name
   */
  static String layer(final String path, final @Nullable String pkg, final String prefix) {
    if (pkg != null && !pkg.isEmpty()) {
      if (pkg.equals(prefix)) return "(root package)";
      return prefix.isEmpty() ? pkg : pkg.substring(prefix.length() + 1);
    }
    final int slash = path.lastIndexOf('/');
    return slash < 0 ? "(root)" : path.substring(0, slash);
  }

  private static Set<String> javaUses(
      final String path,
      final String text,
      final String pkg,
      final Map<String, List<String>> bySimpleName,
      final Map<String, String> byQualifiedName) {
    final Map<String, String> imported = new HashMap<>();
    final Matcher imports = JAVA_IMPORT.matcher(text);
    while (imports.find()) {
      final String target = byQualifiedName.get(imports.group(1));
      if (target != null) imported.put(baseName(target), target);
    }
    final Set<String> out = new LinkedHashSet<>(imported.values());
    final Set<String> seen = new HashSet<>();
    final Matcher names = TYPE_NAME.matcher(text);
    while (names.find()) {
      final String name = names.group();
      if (!seen.add(name) || imported.containsKey(name)) continue;
      final List<String> candidates = bySimpleName.get(name);
      if (candidates == null) continue;
      final String samePackage = byQualifiedName.get(pkg.isEmpty() ? name : pkg + "." + name);
      if (samePackage != null) {
        out.add(samePackage);
      } else if (candidates.size() == 1) {
        out.add(candidates.get(0));
      }
    }
    out.remove(path);
    return out;
  }

  private static Set<String> jsUses(final String path, final String text, final Set<String> files) {
    final Set<String> out = new LinkedHashSet<>();
    final Matcher m = JS_IMPORT.matcher(text);
    while (m.find()) {
      final String base = normalize(directory(path), m.group(1));
      for (final String ext : JS_EXTENSIONS) {
        if (files.contains(base + ext)) {
          out.add(base + ext);
          break;
        }
      }
    }
    return out;
  }

  private static Set<String> pyUses(final String path, final String text, final Set<String> files) {
    final Set<String> out = new LinkedHashSet<>();
    final Matcher m = PY_IMPORT.matcher(text);
    while (m.find()) {
      final String dir = directory(path);
      if (m.group(3) != null) {
        add(out, pyModule(dir, m.group(3), files));
        continue;
      }
      add(out, pyModule(dir, m.group(1), files));
      for (final String name : m.group(2).split(",")) {
        if (name.isBlank()) continue;
        final String module =
            m.group(1).endsWith(".") ? m.group(1) + name.strip() : m.group(1) + "." + name.strip();
        add(out, pyModule(dir, module, files));
      }
    }
    return out;
  }

  private static void add(final Set<String> out, final @Nullable String path) {
    if (path != null) out.add(path);
  }

  /** The repo file a Python module names: relative to the file's folder, else the repo's root. */
  private static @Nullable String pyModule(
      final String dir, final String module, final Set<String> files) {
    int dots = 0;
    while (dots < module.length() && module.charAt(dots) == '.') dots++;
    String base = dir;
    for (int i = 1; i < dots; i++) base = directory(base);
    final String rel = module.substring(dots).replace('.', '/');
    final List<String> tries = new ArrayList<>();
    if (dots > 0 || !dir.isEmpty()) tries.add(join(base, rel));
    if (dots == 0) tries.add(rel);
    for (final String t : tries) {
      if (t.isEmpty()) continue;
      if (files.contains(t + ".py")) return t + ".py";
      if (files.contains(t + "/__init__.py")) return t + "/__init__.py";
    }
    return null;
  }

  private static String normalize(final String dir, final String relative) {
    final List<String> parts = new ArrayList<>();
    if (!dir.isEmpty()) parts.addAll(List.of(dir.split("/")));
    for (final String part : relative.split("/")) {
      if ("..".equals(part)) {
        if (!parts.isEmpty()) parts.remove(parts.size() - 1);
      } else if (!".".equals(part) && !part.isEmpty()) {
        parts.add(part);
      }
    }
    return String.join("/", parts);
  }

  private static String join(final String dir, final String rel) {
    return dir.isEmpty() ? rel : rel.isEmpty() ? dir : dir + "/" + rel;
  }

  private static String directory(final String path) {
    final int slash = path.lastIndexOf('/');
    return slash < 0 ? "" : path.substring(0, slash);
  }

  private static String baseName(final String path) {
    final String name = path.substring(path.lastIndexOf('/') + 1);
    final int dot = name.lastIndexOf('.');
    return dot < 0 ? name : name.substring(0, dot);
  }

  private static String extension(final String path) {
    final String name = path.substring(path.lastIndexOf('/') + 1);
    final int dot = name.lastIndexOf('.');
    return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
  }

  private static String group(final Matcher m, final int group) {
    return m.find() ? m.group(group) : "";
  }
}
