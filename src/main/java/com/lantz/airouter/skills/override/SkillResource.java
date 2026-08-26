package com.lantz.airouter.skills.override;

/**
 * A supporting file bundled alongside a {@code SKILL.md} (e.g. a reference document under the
 * skill's directory). Mirrors the field set of LangChain4j's {@code dev.langchain4j.skills.
 * SkillResource} (which calls this field {@code relativePath} rather than {@code name}); kept
 * alongside the rest of this package's types since {@link Skill} and {@link ClassPathSkillLoader}
 * are not safe to replace with the official module — see {@link
 * com.lantz.airouter.skills.SkillRegistry}'s javadoc for why.
 *
 * @param name the resource's path relative to the skill directory (e.g. {@code
 *     references/tracked-changes.md})
 * @param content the resource's textual content
 */
public record SkillResource(String name, String content) {}
