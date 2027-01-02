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
package net.blantz.airouter.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Spring Boot reads {@code .properties} files as ISO-8859-1, so a UTF-8 character typed into a
 * value (an em dash in a dashboard card title) shows up as mojibake ("â€" plus control characters).
 * Values must use {@code \\uXXXX} escapes instead; comments may hold anything.
 */
class PropertiesEncodingTest {

  private static final Path RESOURCES = Path.of("src/main/resources");

  @Test
  void propertyValuesAreAsciiWithUnicodeEscapes() throws IOException {
    List<String> offenders = new ArrayList<>();
    try (Stream<Path> files = Files.walk(RESOURCES)) {
      for (Path file : files.filter(p -> p.toString().endsWith(".properties")).toList()) {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        for (int i = 0; i < lines.size(); i++) {
          String line = lines.get(i).stripLeading();
          boolean comment = line.startsWith("#") || line.startsWith("!");
          if (!comment && line.chars().anyMatch(c -> c > 126)) {
            offenders.add(RESOURCES.relativize(file) + ":" + (i + 1));
          }
        }
      }
    }
    assertThat(offenders).as("non-ASCII in property values; use \\uXXXX escapes").isEmpty();
  }

  @Test
  void dashboardEscapesDecodeToEmDash() throws IOException {
    Properties dashboard = new Properties();
    try (InputStream in = Files.newInputStream(RESOURCES.resolve("dashboard.properties"))) {
      dashboard.load(in); // ISO-8859-1 plus \\u escapes, the same decoding Spring Boot applies
    }
    assertThat(dashboard.getProperty("dashboard.services[1].name"))
        .isEqualTo("Ollama — Mac Studio M1 Ultra 128");
  }

  @Test
  void dashboardListsEachAppOnceInTheAppsSection() throws IOException {
    Properties dashboard = new Properties();
    try (InputStream in = Files.newInputStream(RESOURCES.resolve("dashboard.properties"))) {
      dashboard.load(in);
    }
    List<String> apps = new ArrayList<>();
    List<String> keys = new ArrayList<>();
    for (String name : dashboard.stringPropertyNames()) {
      if (name.endsWith(".key")) {
        keys.add(dashboard.getProperty(name));
        String section = dashboard.getProperty(name.replace(".key", ".section"), "");
        if ("apps".equals(section)) {
          apps.add(dashboard.getProperty(name));
        }
      }
    }
    assertThat(keys).doesNotHaveDuplicates();
    assertThat(apps)
        .containsExactlyInAnyOrder(
            "spock",
            "mealie_helper",
            "music_maker",
            "poster_maker",
            "word_search",
            "maze_maker",
            "bible",
            "spot_the_difference",
            "trivia_quiz",
            "resume_tailor",
            "java_tips",
            "who_am_i",
            "code_quiz",
            "job_finder");
  }
}
