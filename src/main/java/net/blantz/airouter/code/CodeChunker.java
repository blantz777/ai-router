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

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * Splits a source file at its own structure, so a search hit is a whole method or section rather
 * than a fixed-size window that starts mid-statement.
 *
 * <ul>
 *   <li><b>Java</b> (parsed with JavaParser): one chunk per method or constructor, Javadoc
 *       included, named {@code Type.method(ParamTypes)}; one {@code type} chunk per class, record,
 *       enum or interface holding its declaration and fields (everything before its first method).
 *       A file that does not parse falls back to the line chunker.
 *   <li><b>Everything else</b>: cut points at the language's top-level definitions (Python {@code
 *       def}/{@code class}, JavaScript functions and classes, shell functions, Markdown headings,
 *       Gradle blocks…), packed into chunks of at most {@link #WINDOW} lines.
 * </ul>
 *
 * <p>A piece longer than {@link #MAX_LINES} is split into {@link #WINDOW}-line windows overlapping
 * by {@link #OVERLAP}.
 */
public final class CodeChunker {

  /** A method or section longer than this is split into windows. */
  static final int MAX_LINES = 100;

  /** Window size, in lines, for packed sections and split pieces. */
  static final int WINDOW = 60;

  /** Overlap, in lines, between consecutive windows of one split piece. */
  static final int OVERLAP = 10;

  /** Longest symbol kept for a section (its first definition line). */
  private static final int SYMBOL_CHARS = 100;

  private static final Map<String, String> LANGUAGES =
      Map.ofEntries(
          Map.entry("java", "java"),
          Map.entry("kt", "kotlin"),
          Map.entry("py", "python"),
          Map.entry("js", "javascript"),
          Map.entry("jsx", "javascript"),
          Map.entry("mjs", "javascript"),
          Map.entry("ts", "typescript"),
          Map.entry("tsx", "typescript"),
          Map.entry("sh", "shell"),
          Map.entry("gradle", "gradle"),
          Map.entry("kts", "gradle"),
          Map.entry("md", "markdown"),
          Map.entry("yml", "yaml"),
          Map.entry("yaml", "yaml"),
          Map.entry("html", "html"),
          Map.entry("css", "css"),
          Map.entry("sql", "sql"),
          Map.entry("toml", "toml"),
          Map.entry("plist", "xml"),
          Map.entry("xml", "xml"));

  private static final Pattern JS =
      Pattern.compile(
          "^(?:export\\s+)?(?:default\\s+)?(?:async\\s+)?(?:function\\*?|class)\\s+\\w+"
              + "|^(?:export\\s+)?(?:const|let|var)\\s+\\w+\\s*=");

  private static final Map<String, Pattern> BOUNDARIES =
      Map.ofEntries(
          Map.entry("python", Pattern.compile("^(?:async\\s+def|def|class)\\s+\\w+")),
          Map.entry("javascript", JS),
          Map.entry("typescript", JS),
          Map.entry("kotlin", Pattern.compile("^\\s*(?:fun|class|object|interface)\\s+\\w+")),
          Map.entry("shell", Pattern.compile("^(?:function\\s+)?[\\w-]+\\s*\\(\\)\\s*\\{?")),
          Map.entry("markdown", Pattern.compile("^#{1,4}\\s")),
          Map.entry("gradle", Pattern.compile("^[\\w.]+\\s*(?:\\(.*\\))?\\s*\\{")),
          Map.entry("properties", Pattern.compile("^#")),
          Map.entry("yaml", Pattern.compile("^[\\w-]+:")),
          Map.entry(
              "html",
              Pattern.compile(
                  "^\\s{0,4}<(?:section|div|script|style|h[1-3]|template|main|header|footer)\\b")),
          Map.entry("css", Pattern.compile("^\\S.*\\{")),
          Map.entry(
              "sql",
              Pattern.compile(
                  "^(?:create|alter|insert|select|update|delete)\\b", Pattern.CASE_INSENSITIVE)),
          Map.entry("toml", Pattern.compile("^\\[")));

  private final JavaParser javaParser =
      new JavaParser(
          new ParserConfiguration()
              .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21)
              .setAttributeComments(true));

  /** Creates a chunker. Not thread-safe (JavaParser is not); use one per indexing thread. */
  public CodeChunker() {
    // nothing to set up beyond the parser field
  }

  /**
   * Returns the language a path is indexed as, or {@code null} when its extension is not one the
   * chunker knows.
   *
   * @param path a file path
   * @return the language name, e.g. {@code java} or {@code markdown}
   */
  public static @Nullable String language(final String path) {
    final int dot = path.lastIndexOf('.');
    final int slash = path.lastIndexOf('/');
    if (dot < 0 || dot < slash) return null;
    return LANGUAGES.get(path.substring(dot + 1).toLowerCase(Locale.ROOT));
  }

  /**
   * Splits a file into chunks, in file order. Blank pieces are dropped.
   *
   * @param path the file's path (its extension picks the language; its name is the fallback symbol)
   * @param content the file's text
   * @return the chunks; empty for an empty or blank file
   */
  public List<CodeChunk> chunk(final String path, final String content) {
    final String[] lines = content.split("\n", -1);
    final String language = language(path);
    final String fileName = path.substring(path.lastIndexOf('/') + 1);
    if ("java".equals(language)) {
      final List<CodeChunk> java = javaChunks(lines, content);
      if (!java.isEmpty()) return java;
    }
    return lineChunks(lines, language == null ? null : BOUNDARIES.get(language), fileName);
  }

  // ── Java ─────────────────────────────────────────────────────────────────

  /** The Java chunks; empty when the file does not parse (or holds no type). */
  private List<CodeChunk> javaChunks(final String[] lines, final String content) {
    final ParseResult<CompilationUnit> parsed = javaParser.parse(content);
    if (!parsed.isSuccessful() || parsed.getResult().isEmpty()) return List.of();
    final List<CodeChunk> out = new ArrayList<>();
    for (final TypeDeclaration<?> type : parsed.getResult().get().findAll(TypeDeclaration.class)) {
      typeChunks(type, lines, out);
    }
    return out;
  }

  private static void typeChunks(
      final TypeDeclaration<?> type, final String[] lines, final List<CodeChunk> out) {
    final String typeName = typeName(type);
    final List<CallableDeclaration<?>> callables = new ArrayList<>();
    for (final BodyDeclaration<?> member : type.getMembers()) {
      if (member instanceof CallableDeclaration<?> callable) callables.add(callable);
    }
    final int typeStart = start(type);
    final int typeEnd = type.getEnd().map(p -> p.line).orElse(typeStart);
    final int headerEnd = callables.isEmpty() ? typeEnd : start(callables.get(0)) - 1;
    // Long headers (big field blocks) are capped, not split: the declaration is what matters.
    add(out, lines, typeName, "type", typeStart, Math.min(headerEnd, typeStart + MAX_LINES - 1));
    for (final CallableDeclaration<?> callable : callables) {
      final String kind = callable instanceof ConstructorDeclaration ? "constructor" : "method";
      final String params =
          callable.getParameters().stream()
              .map(p -> p.getType().asString())
              .collect(Collectors.joining(", "));
      final String symbol = typeName + "." + callable.getNameAsString() + "(" + params + ")";
      final int end = callable.getEnd().map(p -> p.line).orElse(start(callable));
      addSplit(out, lines, symbol, kind, start(callable), end);
    }
    // Fields declared after the first method aren't in the header chunk (Ai-router#24).
    for (final BodyDeclaration<?> member : type.getMembers()) {
      if (member instanceof FieldDeclaration field && start(field) > headerEnd) {
        final String names =
            field.getVariables().stream()
                .map(VariableDeclarator::getNameAsString)
                .collect(Collectors.joining(", "));
        final int end = field.getEnd().map(p -> p.line).orElse(start(field));
        add(out, lines, typeName + "." + names, "field", start(field), end);
      }
    }
  }

  /** The type's name, with its enclosing types for a nested one ({@code Outer.Inner}). */
  private static String typeName(final TypeDeclaration<?> type) {
    final StringBuilder name = new StringBuilder(type.getNameAsString());
    Node parent = type.getParentNode().orElse(null);
    while (parent != null) {
      if (parent instanceof TypeDeclaration<?> outer) name.insert(0, outer.getNameAsString() + ".");
      parent = parent.getParentNode().orElse(null);
    }
    return name.toString();
  }

  /** First line of a node, counting its Javadoc or comment. */
  private static int start(final Node node) {
    final int own = node.getBegin().map(p -> p.line).orElse(1);
    return node.getComment().flatMap(Node::getBegin).map(p -> Math.min(p.line, own)).orElse(own);
  }

  // ── Other languages ──────────────────────────────────────────────────────

  /**
   * Cuts at {@code boundary} lines (or after blank lines when there is no pattern), then packs
   * consecutive sections into chunks of at most {@link #WINDOW} lines; a section longer than {@link
   * #MAX_LINES} on its own is split into windows.
   */
  private static List<CodeChunk> lineChunks(
      final String[] lines, final @Nullable Pattern boundary, final String fileName) {
    final List<Integer> cuts = new ArrayList<>();
    cuts.add(0);
    for (int i = 1; i < lines.length; i++) {
      final boolean cut =
          boundary == null
              ? lines[i - 1].isBlank() && !lines[i].isBlank()
              : boundary.matcher(lines[i]).find();
      if (cut) cuts.add(i);
    }
    cuts.add(lines.length);
    final List<CodeChunk> out = new ArrayList<>();
    int packStart = 0;
    for (int c = 1; c < cuts.size(); c++) {
      final int sectionEnd = cuts.get(c);
      final int sectionStart = cuts.get(c - 1);
      if (sectionEnd - packStart > WINDOW && sectionStart > packStart) {
        // The pack is full: emit it and start a new one at this section.
        emitSection(out, lines, boundary, fileName, packStart, sectionStart);
        packStart = sectionStart;
      }
      if (sectionEnd - packStart > MAX_LINES) {
        emitSection(out, lines, boundary, fileName, packStart, sectionEnd);
        packStart = sectionEnd;
      }
    }
    if (packStart < lines.length)
      emitSection(out, lines, boundary, fileName, packStart, lines.length);
    return out;
  }

  /** Emits lines {@code [from, to)} (0-based) as one section, or windows when it is too long. */
  private static void emitSection(
      final List<CodeChunk> out,
      final String[] lines,
      final @Nullable Pattern boundary,
      final String fileName,
      final int from,
      final int to) {
    String symbol = fileName;
    if (boundary != null) {
      for (int i = from; i < to; i++) {
        if (boundary.matcher(lines[i]).find()) {
          symbol = abbreviate(lines[i].strip());
          break;
        }
      }
    }
    addSplit(out, lines, symbol, "section", from + 1, to);
  }

  private static String abbreviate(final String line) {
    return line.length() <= SYMBOL_CHARS ? line : line.substring(0, SYMBOL_CHARS);
  }

  // ── Shared ───────────────────────────────────────────────────────────────

  /** Adds lines {@code start..end} (1-based, inclusive), split into windows when too long. */
  private static void addSplit(
      final List<CodeChunk> out,
      final String[] lines,
      final String symbol,
      final String kind,
      final int start,
      final int end) {
    if (end - start + 1 <= MAX_LINES) {
      add(out, lines, symbol, kind, start, end);
      return;
    }
    for (int from = start; from <= end; from += WINDOW - OVERLAP) {
      final int to = Math.min(end, from + WINDOW - 1);
      add(out, lines, symbol, kind, from, to);
      if (to == end) break;
    }
  }

  /** Adds lines {@code start..end} (1-based, inclusive) unless they are all blank. */
  private static void add(
      final List<CodeChunk> out,
      final String[] lines,
      final String symbol,
      final String kind,
      final int start,
      final int end) {
    final int from = Math.max(1, start);
    final int to = Math.min(lines.length, end);
    if (to < from) return;
    final String code = String.join("\n", java.util.Arrays.copyOfRange(lines, from - 1, to));
    if (!code.isBlank()) out.add(new CodeChunk(symbol, kind, from, to, code));
  }
}
