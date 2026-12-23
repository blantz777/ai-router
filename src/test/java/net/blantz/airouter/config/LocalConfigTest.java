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

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import net.blantz.mcp.api.ToolDefinition;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("LocalConfig default methods")
class LocalConfigTest {

  // Minimal concrete implementation for testing default methods only
  private final LocalConfig config =
      new LocalConfig() {
        @Override
        public String[][] getModelsList() {
          return new String[0][];
        }

        @Override
        public List<ToolDefinition> allToolDefinitions() {
          return List.of();
        }

        @Override
        public String buildPromptMessage(ToolDefinition tool, JsonNode args) {
          return null;
        }

        @Override
        public String getSystemMessage() {
          return "";
        }

        @Override
        public String getDefaultModelUrl() {
          return "http://localhost:11434";
        }

        @Override
        public String getDefaultModelName() {
          return "test";
        }

        @Override
        public String getDefaultModelTimeout() {
          return timeout;
        }

        private String timeout = "180s";

        public void setTimeoutValue(String t) {
          timeout = t;
        }
      };

  @Test
  @DisplayName("getDefaultModelTimeoutMs parses seconds from '180s' → 180000 ms")
  void parsesSecondsTimeout() {
    assertEquals(180_000L, config.getDefaultModelTimeoutMs());
  }

  @Test
  @DisplayName("getDefaultModelTimeoutMs falls back to 180000 when timeout is null")
  void fallbackOnNull() {
    LocalConfig nullTimeout =
        new LocalConfig() {
          @Override
          public String[][] getModelsList() {
            return new String[0][];
          }

          @Override
          public List<ToolDefinition> allToolDefinitions() {
            return List.of();
          }

          @Override
          public String buildPromptMessage(ToolDefinition tool, JsonNode args) {
            return null;
          }

          @Override
          public String getSystemMessage() {
            return "";
          }

          @Override
          public String getDefaultModelUrl() {
            return "";
          }

          @Override
          public String getDefaultModelName() {
            return "";
          }

          @Override
          public String getDefaultModelTimeout() {
            return null;
          }
        };
    assertEquals(180_000L, nullTimeout.getDefaultModelTimeoutMs());
  }

  @Test
  @DisplayName("getDefaultModelTimeoutMs falls back to 180000 when timeout has no 's' suffix")
  void fallbackOnNoSuffix() {
    LocalConfig noSuffix =
        new LocalConfig() {
          @Override
          public String[][] getModelsList() {
            return new String[0][];
          }

          @Override
          public List<ToolDefinition> allToolDefinitions() {
            return List.of();
          }

          @Override
          public String buildPromptMessage(ToolDefinition tool, JsonNode args) {
            return null;
          }

          @Override
          public String getSystemMessage() {
            return "";
          }

          @Override
          public String getDefaultModelUrl() {
            return "";
          }

          @Override
          public String getDefaultModelName() {
            return "";
          }

          @Override
          public String getDefaultModelTimeout() {
            return "180";
          }
        };
    assertEquals(180_000L, noSuffix.getDefaultModelTimeoutMs());
  }

  @Test
  @DisplayName("getDefaultModelTimeoutMs falls back to 180000 when timeout is not a number")
  void fallbackOnNonNumeric() {
    LocalConfig badTimeout =
        new LocalConfig() {
          @Override
          public String[][] getModelsList() {
            return new String[0][];
          }

          @Override
          public List<ToolDefinition> allToolDefinitions() {
            return List.of();
          }

          @Override
          public String buildPromptMessage(ToolDefinition tool, JsonNode args) {
            return null;
          }

          @Override
          public String getSystemMessage() {
            return "";
          }

          @Override
          public String getDefaultModelUrl() {
            return "";
          }

          @Override
          public String getDefaultModelName() {
            return "";
          }

          @Override
          public String getDefaultModelTimeout() {
            return "abcs";
          }
        };
    assertEquals(180_000L, badTimeout.getDefaultModelTimeoutMs());
  }

  @Test
  @DisplayName("getDefaultModelTimeoutMs returns custom value for '60s'")
  void customTimeout() {
    LocalConfig custom =
        new LocalConfig() {
          @Override
          public String[][] getModelsList() {
            return new String[0][];
          }

          @Override
          public List<ToolDefinition> allToolDefinitions() {
            return List.of();
          }

          @Override
          public String buildPromptMessage(ToolDefinition tool, JsonNode args) {
            return null;
          }

          @Override
          public String getSystemMessage() {
            return "";
          }

          @Override
          public String getDefaultModelUrl() {
            return "";
          }

          @Override
          public String getDefaultModelName() {
            return "";
          }

          @Override
          public String getDefaultModelTimeout() {
            return "60s";
          }
        };
    assertEquals(60_000L, custom.getDefaultModelTimeoutMs());
  }
}
