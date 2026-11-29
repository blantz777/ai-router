package com.lantz.airouter.code;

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
  }
}
