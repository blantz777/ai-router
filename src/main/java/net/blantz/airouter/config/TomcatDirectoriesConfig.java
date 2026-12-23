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

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Gives embedded Tomcat fixed working directories instead of new random ones on every start.
 *
 * <p>By default Spring Boot creates {@code tomcat.<port>.<random>} (Tomcat's base directory) and
 * {@code tomcat-docbase.<port>.<random>} (an empty document root, since the fat jar has no static
 * web directory) in {@code java.io.tmpdir} on each start and never removes them, so they pile up
 * across restarts. Pointing both at fixed directories under {@code router.tomcat.dir} means every
 * start reuses the same two directories. Because this JVM then never creates the random-named kind,
 * any found in the temp directory are leftovers from earlier runs and are deleted at startup.
 */
@Configuration
public class TomcatDirectoriesConfig {

  private static final Logger log = LoggerFactory.getLogger(TomcatDirectoriesConfig.class);

  /** Creates the configuration; Spring calls the {@code @Bean} method. */
  public TomcatDirectoriesConfig() {}

  /**
   * Points Tomcat's base directory and document root at fixed directories, and removes the
   * random-named ones earlier runs left in {@code java.io.tmpdir}.
   *
   * @param dir parent directory for {@code base/} and {@code docbase/} ({@code router.tomcat.dir})
   * @param port this server's port; only that port's leftovers are removed
   * @return the customizer Spring Boot applies before creating the web server
   */
  @Bean
  public WebServerFactoryCustomizer<TomcatServletWebServerFactory> tomcatDirectories(
      @Value("${router.tomcat.dir:${user.home}/ai-env/router/tomcat}") final String dir,
      @Value("${server.port:8080}") final int port) {
    return factory -> {
      final Path root = Path.of(dir);
      try {
        final Path base = Files.createDirectories(root.resolve("base"));
        final Path docbase = Files.createDirectories(root.resolve("docbase"));
        factory.setBaseDirectory(base.toFile());
        factory.setDocumentRoot(docbase.toFile());
        log.info("TomcatDirectoriesConfig: base={} docbase={}", base, docbase);
      } catch (IOException e) {
        log.warn(
            "TomcatDirectoriesConfig: cannot create {} — keeping Tomcat's random temp dirs: {}",
            root,
            e.getMessage());
        return;
      }
      final Path tmp = Path.of(System.getProperty("java.io.tmpdir"));
      deleteLeftovers(tmp, "tomcat." + port + ".*");
      deleteLeftovers(tmp, "tomcat-docbase." + port + ".*");
    };
  }

  /**
   * Deletes every directory in {@code tmp} matching {@code glob}, with its contents. Failures are
   * logged, never thrown: a leftover directory is only clutter, not a reason to fail startup.
   *
   * @param tmp the temp directory to clean
   * @param glob file-name glob of the leftover directories
   * @return the number of directories removed
   */
  static int deleteLeftovers(final Path tmp, final String glob) {
    int removed = 0;
    try (DirectoryStream<Path> leftovers = Files.newDirectoryStream(tmp, glob)) {
      for (final Path leftover : leftovers) {
        if (Files.isDirectory(leftover) && deleteTree(leftover)) {
          removed++;
        }
      }
    } catch (IOException e) {
      log.warn("TomcatDirectoriesConfig: could not scan {} for {} — {}", tmp, glob, e.getMessage());
    }
    if (removed > 0) {
      log.info(
          "TomcatDirectoriesConfig: removed {} leftover {} dir(s) from {}", removed, glob, tmp);
    }
    return removed;
  }

  private static boolean deleteTree(final Path dir) {
    try (Stream<Path> tree = Files.walk(dir)) {
      for (final Path p : tree.sorted(Comparator.reverseOrder()).toList()) {
        Files.delete(p);
      }
      return true;
    } catch (IOException e) {
      log.warn("TomcatDirectoriesConfig: could not delete {} — {}", dir, e.getMessage());
      return false;
    }
  }
}
