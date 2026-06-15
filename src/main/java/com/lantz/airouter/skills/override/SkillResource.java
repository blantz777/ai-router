package com.lantz.airouter.skills.override;

/**
 * A supporting file bundled alongside a {@code SKILL.md} (e.g. a reference document under the
 * skill's directory). Mirrors LangChain4j's {@code dev.langchain4j.skills.SkillResource}; this
 * lightweight copy lets Ai-router use the Agent-Skills format while pinned to LangChain4j 1.0.0. On
 * upgrade to the {@code langchain4j-skills} module, replace usages with the official type.
 *
 * @param name the resource's path relative to the skill directory (e.g. {@code
 *     references/tracked-changes.md})
 * @param content the resource's textual content
 */
public record SkillResource(String name, String content) {}
