package com.lantz.airouter.code;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("LocalGraph (edge cases)")
class LocalGraphMutationTest {

  private static Map<String, String> files(final String... pathsAndTexts) {
    final Map<String, String> out = new LinkedHashMap<>();
    for (int i = 0; i < pathsAndTexts.length; i += 2)
      out.put(pathsAndTexts[i], pathsAndTexts[i + 1]);
    return out;
  }

  private static List<String> uses(final Map<String, String> files, final String path) {
    return LocalGraph.build(files).file(path).uses();
  }

  @Test
  @DisplayName("a hidden file's extension and base name: everything after the leading dot")
  void hiddenFiles() {
    final Map<String, String> repo =
        files(
            "a/.java", "package com.x;\nclass Hidden { Lone l; }\n",
            "a/B.java", "package com.x;\nimport com.x.;\nclass B {}\n",
            "a/Lone.java", "package com.x;\nclass Lone {}\n");
    assertEquals(List.of("a/Lone.java"), uses(repo, "a/.java"));
    assertEquals(List.of("a/.java"), uses(repo, "a/B.java"));
    assertEquals("Hi", LocalGraph.summary("x/.sh", "# Hi\n"));
    assertEquals("", LocalGraph.summary("java", "/** Doc. */\nclass A {}\n"));
  }

  @Test
  @DisplayName("only Java files are Java types")
  void onlyJavaTypes() {
    assertEquals(
        List.of(),
        uses(files("docs/Guide.md", "# g\n", "A.java", "class A { Guide g; }\n"), "A.java"));
  }

  @Test
  @DisplayName("the default package resolves its own types first, like any package")
  void defaultPackage() {
    final Map<String, String> repo =
        files(
            "Foo.java", "class Foo {}\n",
            "p/Foo.java", "package p;\nclass Foo {}\n",
            "U.java", "class U { Foo f; }\n",
            "p/V.java", "package p;\nclass V { Foo f; }\n");
    assertEquals(List.of("Foo.java"), uses(repo, "U.java"));
    assertEquals(List.of("p/Foo.java"), uses(repo, "p/V.java"));
  }

  @Test
  @DisplayName("an import picks one of several same-named types, and only that one")
  void imports() {
    final Map<String, String> repo =
        files(
            "m/one/Index.java", "package m.one;\nclass Index {}\n",
            "m/two/Index.java", "package m.two;\nclass Index {}\n",
            "m/three/User.java",
                "package m.three;\nimport m.one.Index;\nclass User { Index i; }\n");
    assertEquals(List.of("m/one/Index.java"), uses(repo, "m/three/User.java"));
    repo.put("m/three/Index.java", "package m.three;\nclass Index {}\n");
    assertEquals(List.of("m/one/Index.java"), uses(repo, "m/three/User.java"));
  }

  @Test
  @DisplayName("clean: the first paragraph ends at a blank line or <p>; 400 chars aren't cut")
  void clean() {
    assertEquals("A", LocalGraph.clean("A\n<p>B"));
    assertEquals("A", LocalGraph.clean("A\n\nB"));
    assertEquals("Text", LocalGraph.clean("<p>\nText"));
    assertEquals("Text", LocalGraph.clean("@see x\nText"));
    final String exact = "x".repeat(LocalGraph.MAX_SUMMARY);
    assertEquals(exact, LocalGraph.clean(exact));
  }

  @Test
  @DisplayName("commonPackage: empty packages are skipped wherever they come; equal ones kept")
  void commonPackage() {
    final Map<String, String> packages = new LinkedHashMap<>();
    packages.put("a", "");
    packages.put("b", "com.x.a");
    packages.put("c", "com.x.b");
    assertEquals("com.x", LocalGraph.commonPackage(packages));
    final Map<String, String> same = new LinkedHashMap<>();
    same.put("a", "com.x");
    same.put("b", "com.x");
    assertEquals("com.x", LocalGraph.commonPackage(same));
    final Map<String, String> siblings = new LinkedHashMap<>();
    siblings.put("a", "com.x.a");
    siblings.put("b", "com.x.b");
    assertEquals("com.x", LocalGraph.commonPackage(siblings));
  }

  @Test
  @DisplayName("layer: a path with a leading slash has an empty directory")
  void layer() {
    assertEquals("", LocalGraph.layer("/a.txt", null, ""));
  }

  @Test
  @DisplayName("Python: blank names, root-relative imports and the empty module are skipped")
  void python() {
    assertEquals(List.of(), uses(files("a.py", "from pkg import a, \n", "pkg/.py", ""), "a.py"));
    assertEquals(
        List.of("helper.py"),
        uses(files("top.py", "from . import helper\n", "helper.py", ""), "top.py"));
    assertEquals(
        List.of(),
        uses(files("tools/a.py", "from .helpers import x\n", "helpers.py", ""), "tools/a.py"));
    assertEquals(List.of(), uses(files("top.py", "from . import nothing\n", ".py", ""), "top.py"));
  }

  @Test
  @DisplayName("JavaScript: relative paths from the root, .. and doubled slashes normalize")
  void javascript() {
    assertEquals(
        List.of("Nav.jsx"),
        uses(files("App.jsx", "import Nav from './Nav';\n", "Nav.jsx", ""), "App.jsx"));
    assertEquals(
        List.of("web/src/App.jsx"),
        uses(
            files(
                "web/src/components/Nav.jsx", "import App from '../App';\n",
                "web/src/App.jsx", ""),
            "web/src/components/Nav.jsx"));
    assertEquals(
        List.of("b.js"), uses(files("a.js", "import b from '../b';\n", "b.js", ""), "a.js"));
    assertEquals(
        List.of("web/lib/n.js"),
        uses(files("web/x.js", "import n from './lib//n';\n", "web/lib/n.js", ""), "web/x.js"));
  }

  @Test
  @DisplayName("Python: 'from . import' in a package names its __init__.py")
  void packageInit() {
    assertEquals(
        List.of("pkg/__init__.py"),
        uses(files("pkg/a.py", "from . import x\n", "pkg/__init__.py", ""), "pkg/a.py"));
  }
}
