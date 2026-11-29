package com.lantz.airouter.code;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@DisplayName("CodeRepos")
class CodeReposTest {

  private static CodeRepos repos(final String... roots) {
    return withGraph("ua", roots);
  }

  private static CodeRepos withGraph(final String graph, final String... roots) {
    final CodeSearchProperties props = new CodeSearchProperties();
    props.setRoots(List.of(roots));
    props.setGraph(graph);
    return new CodeRepos(props);
  }

  @Test
  @DisplayName("local graphs: built from an index run's files and kept; none: always EMPTY")
  void localAndNone(@TempDir final Path dir) throws Exception {
    final Path repo = repo(dir.resolve("r"));
    final java.util.Map<String, String> texts =
        java.util.Map.of("A.java", "/** Does A. */\nclass A {}\n");
    final CodeRepos local = withGraph(null, dir.toString());
    assertSame(CodeGraph.EMPTY, local.graph(repo), "before the first run");
    final CodeGraph built = local.graph(repo, texts);
    assertEquals("Does A.", built.file("A.java").summary());
    assertSame(built, local.graph("r"));
    final CodeRepos none = withGraph(" NONE ", dir.toString());
    assertSame(CodeGraph.EMPTY, none.graph(repo, texts));
    assertSame(CodeGraph.EMPTY, none.graph(repo));
  }

  private static Path repo(final Path dir) throws Exception {
    Files.createDirectories(dir.resolve(".git"));
    return dir;
  }

  @Test
  @DisplayName("a root is a repo itself or a folder of repos; missing roots and non-repos skipped")
  void discovery(@TempDir final Path dir) throws Exception {
    final Path single = repo(dir.resolve("single"));
    final Path group = dir.resolve("group");
    repo(group.resolve("b"));
    repo(group.resolve("a"));
    Files.createDirectories(group.resolve("not-a-repo"));
    Files.writeString(group.resolve("file.txt"), "x");
    final var found =
        repos(single.toString(), " " + group + " ", dir.resolve("missing").toString()).repos();
    assertEquals(List.of("single", "a", "b"), List.copyOf(found.keySet()));
    assertEquals(group.resolve("a"), found.get("a"));
  }

  @Test
  @DisplayName("graphs are cached until the file changes; no graph or unknown repo gives EMPTY")
  void graphs(@TempDir final Path dir) throws Exception {
    final Path repo = repo(dir.resolve("r"));
    final CodeRepos repos = repos(dir.toString());
    assertSame(CodeGraph.EMPTY, repos.graph(repo));
    assertSame(CodeGraph.EMPTY, repos.graph("unknown"));
    final Path file = repo.resolve(".ua/knowledge-graph.json");
    Files.createDirectories(file.getParent());
    Files.writeString(file, CodeGraphTest.GRAPH);
    final CodeGraph first = repos.graph("r");
    assertEquals("File A.", first.file("A.java").summary());
    assertSame(first, repos.graph(repo), "cached");
    Files.setLastModifiedTime(file, FileTime.fromMillis(1000));
    assertNotSame(first, repos.graph(repo), "re-read after a change");
    Files.delete(file);
    assertSame(CodeGraph.EMPTY, repos.graph(repo));
  }
}
