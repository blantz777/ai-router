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
package net.blantz.airouter.classifier;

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
