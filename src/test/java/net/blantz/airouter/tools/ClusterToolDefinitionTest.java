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
package net.blantz.airouter.tools;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.function.Predicate;
import net.blantz.airouter.utils.ToolMode;
import net.blantz.mcp.api.ToolDefinition;
import net.blantz.mcp.api.ToolExecutor;
import net.blantz.mcp.api.ToolParameter;
import org.junit.jupiter.api.Test;

class ClusterToolDefinitionTest {

  private static final ToolExecutor EXEC = (args, key) -> null;
  private static final Predicate<String> MATCH = s -> s.contains("x");
  private static final List<ToolParameter> PARAMS = List.of(new ToolParameter("p", "desc"));

  private static ClusterToolDefinition full(
      final boolean narration, final ToolMode usage, final boolean confirm) {
    return new ClusterToolDefinition(
        "n", "d", PARAMS, MATCH, EXEC, narration, usage, "src", confirm);
  }

  private static void assertSameBase(final ClusterToolDefinition def) {
    assertThat(def.name()).isEqualTo("n");
    assertThat(def.description()).isEqualTo("d");
    assertThat(def.parameters()).isEqualTo(PARAMS);
    assertThat(def.matcher()).isSameAs(MATCH);
    assertThat(def.executor()).isSameAs(EXEC);
    assertThat(def.source()).isEqualTo("src");
  }

  @Test
  void fullConstructorKeepsFlags() {
    ClusterToolDefinition t = full(true, ToolMode.BOTH, true);
    assertThat(t.needsNarration()).isTrue();
    assertThat(t.requiresConfirmation()).isTrue();
    assertThat(t.usage()).isEqualTo(ToolMode.BOTH);
    ClusterToolDefinition f = full(false, ToolMode.MCP, false);
    assertThat(f.needsNarration()).isFalse();
    assertThat(f.requiresConfirmation()).isFalse();
  }

  @Test
  void shortConstructorsDefault() {
    ClusterToolDefinition s = new ClusterToolDefinition("n", "d", PARAMS, MATCH, EXEC);
    assertThat(s.needsNarration()).isFalse();
    assertThat(s.requiresConfirmation()).isFalse();
    assertThat(s.usage()).isEqualTo(ToolMode.MCP);
    assertThat(s.source()).isEqualTo("internal");
    ClusterToolDefinition e =
        new ClusterToolDefinition("n", "d", PARAMS, MATCH, EXEC, true, ToolMode.LLM, "src");
    assertThat(e.needsNarration()).isTrue();
    assertThat(e.requiresConfirmation()).isFalse();
  }

  @Test
  void withNarrationChangesOnlyNarration() {
    ClusterToolDefinition base = full(false, ToolMode.BOTH, true);
    ClusterToolDefinition c = base.withNarration(true);
    assertSameBase(c);
    assertThat(c.needsNarration()).isTrue();
    assertThat(c.usage()).isEqualTo(ToolMode.BOTH);
    assertThat(c.requiresConfirmation()).isTrue();
    assertThat(full(true, ToolMode.MCP, false).withNarration(false).needsNarration()).isFalse();
  }

  @Test
  void withUsageChangesOnlyUsage() {
    ClusterToolDefinition c = full(true, ToolMode.MCP, true).withUsage(ToolMode.BOTH);
    assertSameBase(c);
    assertThat(c.usage()).isEqualTo(ToolMode.BOTH);
    assertThat(c.needsNarration()).isTrue();
    assertThat(c.requiresConfirmation()).isTrue();
  }

  @Test
  void withConfirmationChangesOnlyConfirmation() {
    ClusterToolDefinition c = full(true, ToolMode.BOTH, false).withConfirmation(true);
    assertSameBase(c);
    assertThat(c.requiresConfirmation()).isTrue();
    assertThat(c.needsNarration()).isTrue();
    assertThat(c.usage()).isEqualTo(ToolMode.BOTH);
    assertThat(c.withConfirmation(false).requiresConfirmation()).isFalse();
  }

  @Test
  void fromWrapsBaseDefinition() {
    ToolDefinition base = new ToolDefinition("n", "d", PARAMS, MATCH, EXEC, "src");
    ClusterToolDefinition c = ClusterToolDefinition.from(base);
    assertSameBase(c);
    assertThat(c.usage()).isEqualTo(ToolMode.BOTH);
    assertThat(c.needsNarration()).isFalse();
    assertThat(c.requiresConfirmation()).isFalse();
  }
}
