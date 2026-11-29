package com.lantz.airouter.classifier;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class SearchAliasesTest {

  @Test
  void aJavaReleaseAlsoSearchesAsItsJdk() {
    assertThat(SearchAliases.expand("Describe for me the changes in Java version 28"))
        .isEqualTo("Describe for me the changes in Java version 28 (JDK 28)");
    assertThat(SearchAliases.expand("What were the major changes in Java 27?"))
        .isEqualTo("What were the major changes in Java 27? (JDK 27)");
    assertThat(SearchAliases.expand("java se 21 features"))
        .isEqualTo("java se 21 features (JDK 21)");
  }

  @Test
  void eachReleaseOnceAndNoneTheQueryAlreadyNames() {
    assertThat(SearchAliases.expand("Java 27 vs Java 28, and Java 28 again"))
        .isEqualTo("Java 27 vs Java 28, and Java 28 again (JDK 27, JDK 28)");
    assertThat(SearchAliases.expand("Java 28 (JDK 28) changes"))
        .isEqualTo("Java 28 (JDK 28) changes");
  }

  @Test
  void anythingElseIsUnchanged() {
    assertThat(SearchAliases.expand("What is Java JPA?")).isEqualTo("What is Java JPA?");
    assertThat(SearchAliases.expand("Java 2D graphics")).isEqualTo("Java 2D graphics");
    assertThat(SearchAliases.expand("Java 8u202 download")).isEqualTo("Java 8u202 download");
    assertThat(SearchAliases.expand("Java 1.8 vs 11")).isEqualTo("Java 1.8 vs 11");
    assertThat(SearchAliases.expand("JavaScript 2024")).isEqualTo("JavaScript 2024");
    assertThat(SearchAliases.expand("")).isEmpty();
    assertThat(SearchAliases.expand(null)).isNull();
  }
}
