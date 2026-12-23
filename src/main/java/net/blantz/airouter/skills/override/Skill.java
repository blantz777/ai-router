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

import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * A single agent skill: a name, an LLM-facing description, the instruction {@code content} that is
 * surfaced when the skill is activated, plus any bundled {@link SkillResource}s and skill-scoped
 * tools.
 *
 * <p>Mirrors the field set of LangChain4j's {@code dev.langchain4j.skills.Skill} (name,
 * description, content, resources, tools), but intentionally does not mirror its validation: the
 * official {@code AbstractSkill} rejects a null/blank {@code name} or {@code description} at
 * construction time, which {@link ClassPathSkillLoader} relies on this type tolerating (a
 * front-matter-less {@code SKILL.md} yields an empty description) — see {@link
 * net.blantz.airouter.skills.SkillRegistry}'s javadoc. Construct via {@link #builder()} — e.g.
 * {@code Skill.builder().name("docx").description("...").content("...").build()}.
 *
 * @param name the unique skill identifier (from {@code SKILL.md} front matter {@code name})
 * @param description the LLM-facing description used in the available-skills catalogue
 * @param content the full instructions revealed to the LLM when the skill is activated
 * @param resources bundled supporting files; never {@code null}
 * @param tools skill-scoped tool instances; never {@code null} (unused by the lightweight
 *     integration, kept for parity with the official API)
 */
public record Skill(
    String name,
    String description,
    String content,
    List<SkillResource> resources,
    List<Object> tools) {

  /**
   * Canonical constructor; defensively copies the lists and coerces {@code null} to empty.
   *
   * @param name the skill identifier
   * @param description the LLM-facing description
   * @param content the activation instructions
   * @param resources bundled resources (may be {@code null})
   * @param tools skill-scoped tools (may be {@code null})
   */
  public Skill(
      final String name,
      final String description,
      final String content,
      final List<SkillResource> resources,
      final List<Object> tools) {
    this.name = name;
    this.description = description;
    this.content = content;
    this.resources = resources == null ? List.of() : List.copyOf(resources);
    this.tools = tools == null ? List.of() : List.copyOf(tools);
  }

  /**
   * Returns a new builder.
   *
   * @return a fresh {@link Builder}
   */
  public static Builder builder() {
    return new Builder();
  }

  /** Fluent builder for {@link Skill}, matching the official {@code Skill.builder()} shape. */
  public static final class Builder {

    private @Nullable String name;
    private @Nullable String description;
    private String content = "";
    private List<SkillResource> resources = List.of();
    private List<Object> tools = List.of();

    private Builder() {}

    /**
     * Sets the skill name.
     *
     * @param name the unique skill identifier
     * @return this builder
     */
    public Builder name(final @Nullable String name) {
      this.name = name;
      return this;
    }

    /**
     * Sets the LLM-facing description.
     *
     * @param description the description
     * @return this builder
     */
    public Builder description(final @Nullable String description) {
      this.description = description;
      return this;
    }

    /**
     * Sets the activation instruction content.
     *
     * @param content the instructions
     * @return this builder
     */
    public Builder content(final String content) {
      this.content = content;
      return this;
    }

    /**
     * Sets the bundled resources.
     *
     * @param resources the supporting files
     * @return this builder
     */
    public Builder resources(final List<SkillResource> resources) {
      this.resources = resources;
      return this;
    }

    /**
     * Sets the skill-scoped tools.
     *
     * @param tools the tool instances
     * @return this builder
     */
    public Builder tools(final Object... tools) {
      this.tools = List.of(tools);
      return this;
    }

    /**
     * Builds the immutable {@link Skill}.
     *
     * @return the built skill
     */
    public Skill build() {
      return new Skill(
          Objects.requireNonNullElse(name, ""),
          Objects.requireNonNullElse(description, ""),
          content,
          resources,
          tools);
    }
  }
}
