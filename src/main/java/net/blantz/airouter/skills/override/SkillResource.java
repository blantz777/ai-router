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

/**
 * A supporting file bundled alongside a {@code SKILL.md} (e.g. a reference document under the
 * skill's directory). Mirrors the field set of LangChain4j's {@code dev.langchain4j.skills.
 * SkillResource} (which calls this field {@code relativePath} rather than {@code name}); kept
 * alongside the rest of this package's types since {@link Skill} and {@link ClassPathSkillLoader}
 * are not safe to replace with the official module — see {@link
 * net.blantz.airouter.skills.SkillRegistry}'s javadoc for why.
 *
 * @param name the resource's path relative to the skill directory (e.g. {@code
 *     references/tracked-changes.md})
 * @param content the resource's textual content
 */
public record SkillResource(String name, String content) {}
