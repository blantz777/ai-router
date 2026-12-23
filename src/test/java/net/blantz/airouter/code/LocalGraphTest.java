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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("LocalGraph")
class LocalGraphTest {

  private static final String MAIN = "src/main/java/com/x/app/";
  private static final String TEST = "src/test/java/com/x/app/";

  /** A small repo: path, text, path, text, ... */
  private static Map<String, String> files(final String... pathsAndTexts) {
    final Map<String, String> out = new LinkedHashMap<>();
    for (int i = 0; i < pathsAndTexts.length; i += 2)
      out.put(pathsAndTexts[i], pathsAndTexts[i + 1]);
    return out;
  }

  private static List<String> uses(final Map<String, String> files, final String path) {
    return LocalGraph.build(files).file(path).uses();
  }

  private static Map<String, String> repo() {
    final Map<String, String> files = new LinkedHashMap<>();
    files.put(
        MAIN + "code/Search.java",
        """
        package com.x.app.code;

        import com.x.app.store.Store;
        import java.util.List;

        /**
         * Searches the {@code code} collection with {@link Store#find}, best
         * <b>first</b>.
         *
         * <p>More detail that is left out.
         */
        @Deprecated
        public final class Search {
          Index index; // same package, no import
          Store store;
          Missing missing;
        }
        """);
    files.put(
        MAIN + "code/Index.java",
        "package com.x.app.code;\n/** The index. */\nrecord Index() {}\n");
    files.put(
        MAIN + "store/Store.java",
        "package com.x.app.store;\n// no Javadoc\npublic class Store { Search s; }\n");
    files.put(MAIN + "App.java", "package com.x.app;\n/** @author nobody */\nclass App {}\n");
    files.put(MAIN + "other/Index.java", "package com.x.app.other;\nclass Index {}\n");
    files.put(MAIN + "other/Lone.java", "package com.x.app.other;\nclass Lone {}\n");
    files.put(
        MAIN + "web/Page.java",
        "package com.x.app.web;\nclass Page { Lone lone; Index ambiguous; }\n");
    files.put(
        TEST + "code/SearchTest.java",
        "package com.x.app.code;\nclass SearchTest { Search s; SearchHelper h; }\n");
    files.put(TEST + "code/SearchHelper.java", "package com.x.app.code;\nclass SearchHelper {}\n");
    files.put(
        "web/src/App.jsx",
        "/**\n * The app shell.\n */\nimport Nav from './components/Nav';\n"
            + "import x from '../outside';\nimport React from 'react';\n");
    files.put(
        "web/src/components/Nav.jsx",
        "// The navigation bar.\n// Second line.\nexport default 1;\n");
    files.put("web/src/components/index.js", "export * from './Nav.jsx';\nrequire('./gone');\n");
    files.put("web/src/main.ts", "'use strict';\n/* Boots it. */\nimport c from './components';\n");
    files.put(
        "tools/run.py",
        "#!/usr/bin/env python3\n\"\"\"Runs the tools.\n\nDetail.\n\"\"\"\n"
            + "import helpers\nfrom pkg import mod\nfrom . import sibling\nfrom .. import top\n"
            + "import os\n");
    files.put("tools/helpers.py", "r'''Helps.'''\n");
    files.put("tools/sibling.py", "x = 1\n");
    files.put("top.py", "import tools.helpers\nfrom .missing import y\n");
    files.put("pkg/__init__.py", "");
    files.put("pkg/mod.py", "");
    files.put("deploy.sh", "#!/bin/bash\n# Deploys the app.\n# Then checks it.\nset -e\n");
    files.put("README.md", "# App\n");
    return files;
  }

  @Test
  @DisplayName("Java: summary from the type's Javadoc, layer from the package, uses and tests")
  void java() {
    final CodeGraph g = LocalGraph.build(repo());
    final CodeGraph.FileInfo search = g.file(MAIN + "code/Search.java");
    assertEquals("Searches the code collection with Store#find, best first.", search.summary());
    assertEquals("code", search.layer());
    assertEquals(List.of(MAIN + "code/Index.java", MAIN + "store/Store.java"), search.uses());
    assertEquals(List.of(MAIN + "store/Store.java"), search.usedBy());
    assertEquals(List.of(TEST + "code/SearchTest.java"), search.testedBy());
    assertEquals("", g.file(MAIN + "store/Store.java").summary());
    assertEquals("", g.file(MAIN + "App.java").summary(), "a tag-only Javadoc says nothing");
    assertEquals("(root package)", g.file(MAIN + "App.java").layer());
    assertEquals(
        List.of(MAIN + "other/Lone.java"),
        g.file(MAIN + "web/Page.java").uses(),
        "an ambiguous simple name outside the package is left out");
    assertEquals(
        List.of(TEST + "code/SearchHelper.java"),
        g.file(TEST + "code/SearchTest.java").uses(),
        "a test's use of another test file stays a use");
    assertEquals("code", g.file(TEST + "code/SearchTest.java").layer());
  }

  @Test
  @DisplayName("JavaScript, Python and shell: leading comments, relative imports, folders")
  void others() {
    final CodeGraph g = LocalGraph.build(repo());
    final CodeGraph.FileInfo app = g.file("web/src/App.jsx");
    assertEquals("The app shell.", app.summary());
    assertEquals("web/src", app.layer());
    assertEquals(List.of("web/src/components/Nav.jsx"), app.uses());
    assertEquals(
        "The navigation bar. Second line.", g.file("web/src/components/Nav.jsx").summary());
    assertEquals("Boots it.", g.file("web/src/main.ts").summary());
    assertEquals(List.of("web/src/components/index.js"), g.file("web/src/main.ts").uses());
    final CodeGraph.FileInfo run = g.file("tools/run.py");
    assertEquals("Runs the tools.", run.summary());
    assertEquals(
        List.of("pkg/__init__.py", "pkg/mod.py", "tools/helpers.py", "tools/sibling.py", "top.py"),
        run.uses());
    assertEquals("Helps.", g.file("tools/helpers.py").summary());
    assertEquals(List.of("tools/helpers.py"), g.file("top.py").uses());
    assertEquals("(root)", g.file("top.py").layer());
    assertEquals("Deploys the app. Then checks it.", g.file("deploy.sh").summary());
    assertEquals("", g.file("README.md").summary());
  }

  @Test
  @DisplayName("a hidden file's extension and base name: everything after the leading dot")
  void aHiddenFilesNameIsWhatFollowsItsDot() {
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
  void onlyJavaFilesAreJavaTypes() {
    assertEquals(
        List.of(),
        uses(files("docs/Guide.md", "# g\n", "A.java", "class A { Guide g; }\n"), "A.java"));
  }

  @Test
  @DisplayName("the default package resolves its own types first, like any package")
  void aTypeInTheSamePackageComesFirstEvenInTheDefaultPackage() {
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
  void anImportPicksOneOfSeveralSameNamedTypes() {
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
  @DisplayName("JavaScript: relative paths from the root, .. and doubled slashes normalize")
  void javascriptImportPathsAreNormalized() {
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
  @DisplayName(
      "Python: blank names, imports above the root and the empty module are skipped; 'from ."
          + " import' in a package names its __init__.py")
  void pythonImportsThatNameNoFileAreSkipped() {
    assertEquals(List.of(), uses(files("a.py", "from pkg import a, \n", "pkg/.py", ""), "a.py"));
    assertEquals(
        List.of("helper.py"),
        uses(files("top.py", "from . import helper\n", "helper.py", ""), "top.py"));
    assertEquals(
        List.of(),
        uses(files("tools/a.py", "from .helpers import x\n", "helpers.py", ""), "tools/a.py"));
    assertEquals(List.of(), uses(files("top.py", "from . import nothing\n", ".py", ""), "top.py"));
    assertEquals(
        List.of("pkg/__init__.py"),
        uses(files("pkg/a.py", "from . import x\n", "pkg/__init__.py", ""), "pkg/a.py"));
  }

  @Test
  @DisplayName("clean: the first paragraph ends at a blank line or <p>; 400 chars aren't cut")
  void aSummaryIsTheCommentsFirstParagraph() {
    assertEquals("A", LocalGraph.clean("A\n<p>B"));
    assertEquals("A", LocalGraph.clean("A\n\nB"));
    assertEquals("Text", LocalGraph.clean("<p>\nText"));
    assertEquals("Text", LocalGraph.clean("@see x\nText"));
    final String exact = "x".repeat(LocalGraph.MAX_SUMMARY);
    assertEquals(exact, LocalGraph.clean(exact));
  }

  @Test
  @DisplayName("embedKey follows the file's summary; long summaries are cut")
  void embedKey() {
    final Map<String, String> files = repo();
    final CodeGraph before = LocalGraph.build(files);
    files.put(MAIN + "store/Store.java", "package com.x.app.store;\npublic class Store { }\n");
    final CodeGraph after = LocalGraph.build(files);
    final String search = MAIN + "code/Search.java";
    assertEquals(before.embedKey(search), after.embedKey(search), "a related file's edit");
    assertEquals("local", after.version());
    files.put(
        MAIN + "code/Index.java", "package com.x.app.code;\n/** Changed. */\nrecord Index() {}\n");
    assertNotEquals(
        after.embedKey(MAIN + "code/Index.java"),
        LocalGraph.build(files).embedKey(MAIN + "code/Index.java"));
    final String longText = "word ".repeat(200);
    final String cut = LocalGraph.clean(longText);
    assertEquals(LocalGraph.MAX_SUMMARY, cut.length());
    assertTrue(cut.endsWith("…"));
    assertEquals("Mixed", LocalGraph.clean("\n * Mixed\n * @param x\n * after"));
  }

  @Test
  @DisplayName("no common package: layers are full packages; no Java at all: no prefix")
  void packages() {
    assertEquals("", LocalGraph.commonPackage(Map.of()));
    assertEquals("", LocalGraph.commonPackage(Map.of("a", "", "b", "org.y", "c", "com.x")));
    assertEquals("com.x", LocalGraph.commonPackage(Map.of("a", "com.x.a", "b", "com.x")));
    assertEquals("org.y", LocalGraph.layer("A.java", "org.y", ""));
    assertEquals("(root)", LocalGraph.layer("A.java", "", ""));
    assertEquals("", LocalGraph.layer("/a.txt", null, ""), "a leading slash: an empty folder");
    // Empty packages are skipped wherever they come; equal ones and siblings keep what they share.
    final Map<String, String> emptyFirst = new LinkedHashMap<>();
    emptyFirst.put("a", "");
    emptyFirst.put("b", "com.x.a");
    emptyFirst.put("c", "com.x.b");
    assertEquals("com.x", LocalGraph.commonPackage(emptyFirst));
    final Map<String, String> same = new LinkedHashMap<>();
    same.put("a", "com.x");
    same.put("b", "com.x");
    assertEquals("com.x", LocalGraph.commonPackage(same));
    final Map<String, String> siblings = new LinkedHashMap<>();
    siblings.put("a", "com.x.a");
    siblings.put("b", "com.x.b");
    assertEquals("com.x", LocalGraph.commonPackage(siblings));
  }
}
