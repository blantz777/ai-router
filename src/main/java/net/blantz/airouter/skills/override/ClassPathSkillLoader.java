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
package net.blantz.airouter.skills.override;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.io.support.ResourcePatternResolver;

/**
 * Loads {@link Skill}s from the classpath using the Agent-Skills layout: each skill is a directory
 * containing a {@code SKILL.md} (YAML front matter {@code name}/{@code description} + instruction
 * body); sibling files (except {@code scripts/}) load as {@link SkillResource}s.
 *
 * <p>Deliberately more lenient than LangChain4j's own {@code
 * dev.langchain4j.skills.ClassPathSkillLoader} (same {@code loadSkills(String)} entry point, but
 * not a safe substitute for it — see {@link net.blantz.airouter.skills.SkillRegistry}'s javadoc for
 * the specific, verified incompatibilities): a {@code SKILL.md} without YAML front matter falls
 * back to the directory name instead of throwing, and a skill directory missing {@code SKILL.md} is
 * skipped with a warning instead of aborting the whole batch.
 */
public final class ClassPathSkillLoader {

  private static final Logger log = LoggerFactory.getLogger(ClassPathSkillLoader.class);
  private static final String MANIFEST = "SKILL.md";

  private static final ResourcePatternResolver RESOLVER = new PathMatchingResourcePatternResolver();

  private ClassPathSkillLoader() {}

  /**
   * Loads all skills under the given classpath base directory (e.g. {@code "skills"}).
   *
   * @param basePath the classpath-relative base directory holding skill subdirectories
   * @return the loaded skills (a skill directory without a {@code SKILL.md} is skipped); never
   *     {@code null}
   */
  public static List<Skill> loadSkills(final String basePath) {
    final String base = trimSlashes(basePath);
    final Map<String, List<Resource>> byDir = new LinkedHashMap<>();
    try {
      for (final Resource resource : RESOLVER.getResources("classpath*:" + base + "/**")) {
        if (!resource.isReadable()) {
          continue;
        }
        final String rel = relativePath(resource, base);
        final int slash = rel == null ? -1 : rel.indexOf('/');
        if (slash > 0) {
          byDir
              .computeIfAbsent(
                  Objects.requireNonNull(rel, "slash > 0").substring(0, slash),
                  k -> new ArrayList<>())
              .add(resource);
        }
      }
    } catch (IOException e) {
      log.warn("ClassPathSkillLoader: could not scan classpath:{}/** — {}", base, e.getMessage());
    }

    final List<Skill> skills = new ArrayList<>();
    for (final Map.Entry<String, List<Resource>> entry : byDir.entrySet()) {
      final Skill skill = buildSkill(entry.getKey(), entry.getValue(), base);
      if (skill != null) {
        skills.add(skill);
      }
    }
    log.info("ClassPathSkillLoader: loaded {} skill(s) from classpath:{}/", skills.size(), base);
    return List.copyOf(skills);
  }

  // ── Helpers ─────────────────────────────────────────────────────────────────

  private static @Nullable Skill buildSkill(
      final String dir, final List<Resource> resources, final String base) {
    String manifest = null;
    final List<SkillResource> bundled = new ArrayList<>();
    for (final Resource resource : resources) {
      final String inDir =
          Objects.requireNonNull(relativePath(resource, base), "grouped by it")
              .substring(dir.length() + 1);
      if (MANIFEST.equals(inDir)) {
        manifest = read(resource);
      } else if (!inDir.startsWith("scripts/")) {
        final String content = read(resource);
        if (content != null) {
          bundled.add(new SkillResource(inDir, content));
        }
      }
    }
    final Skill result;
    if (manifest == null) {
      log.warn("ClassPathSkillLoader: skill dir '{}' has no {} — skipping", dir, MANIFEST);
      result = null;
    } else {
      final Parsed parsed = parseManifest(manifest);
      result =
          Skill.builder()
              .name(parsed.name() != null ? parsed.name() : dir)
              .description(parsed.description())
              .content(parsed.content())
              .resources(bundled)
              .build();
    }
    return result;
  }

  /**
   * Parses a {@code SKILL.md} into front-matter fields and body. Recognises a leading {@code ---}
   * fenced YAML block with {@code name}/{@code description} keys; everything after the closing
   * {@code ---} is the content. A document without front matter yields {@code name=null}, {@code
   * description=""}, and the whole text as content.
   *
   * @param markdown the raw {@code SKILL.md} text
   * @return the parsed fields
   */
  static Parsed parseManifest(final String markdown) {
    final String normalized = markdown.replace("\r\n", "\n").replace('\r', '\n');
    String name = null;
    String description = "";
    String content = normalized.strip();

    if (normalized.startsWith("---\n")) {
      final int end = normalized.indexOf("\n---", 4);
      if (end > 0) {
        final String front = normalized.substring(4, end);
        for (final String line : front.split("\n")) {
          final int colon = line.indexOf(':');
          if (colon > 0) {
            final String key = line.substring(0, colon).trim();
            final String value = unquote(line.substring(colon + 1).trim());
            if ("name".equals(key)) {
              name = value;
            } else if ("description".equals(key)) {
              description = value;
            }
          }
        }
        // Body starts after the closing "---" line.
        final int bodyStart = normalized.indexOf('\n', end + 1);
        content = bodyStart < 0 ? "" : normalized.substring(bodyStart + 1).strip();
      }
    }
    return new Parsed(name, description, content);
  }

  private static String unquote(final String value) {
    final String result;
    if (value.length() >= 2
        && (value.startsWith("\"") && value.endsWith("\"")
            || value.startsWith("'") && value.endsWith("'"))) {
      result = value.substring(1, value.length() - 1);
    } else {
      result = value;
    }
    return result;
  }

  private static String trimSlashes(final String path) {
    String p = path;
    while (p.startsWith("/")) {
      p = p.substring(1);
    }
    while (p.endsWith("/")) {
      p = p.substring(0, p.length() - 1);
    }
    return p;
  }

  /** Returns the resource path relative to {@code /<base>/}, or {@code null} if not under it. */
  private static @Nullable String relativePath(final Resource resource, final String base) {
    String result = null;
    try {
      final String uri = resource.getURI().toString();
      final String marker = "/" + base + "/";
      final int idx = uri.lastIndexOf(marker);
      if (idx >= 0) {
        result = uri.substring(idx + marker.length());
      }
    } catch (IOException e) {
      log.debug("ClassPathSkillLoader: cannot resolve URI for {} — {}", resource, e.getMessage());
    }
    return result;
  }

  private static @Nullable String read(final Resource resource) {
    String result = null;
    try (InputStream in = resource.getInputStream()) {
      result = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      log.warn("ClassPathSkillLoader: could not read {} — {}", resource, e.getMessage());
    }
    return result;
  }

  /**
   * Parsed {@code SKILL.md} fields.
   *
   * @param name the front-matter name, or {@code null} if absent
   * @param description the front-matter description, or empty
   * @param content the instruction body
   */
  record Parsed(@Nullable String name, @Nullable String description, String content) {}
}
