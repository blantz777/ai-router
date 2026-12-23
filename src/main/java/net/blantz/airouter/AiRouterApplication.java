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
package net.blantz.airouter;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Spring Boot entry point for the AI Router application.
 *
 * <p>Starts the embedded Tomcat server and initializes the full Spring context, including agent
 * beans, memory providers, MCP tool registry, and all protocol controllers (Anthropic, OpenAI,
 * Ollama, Gemini).
 *
 * <p>{@link EnableScheduling} enables the {@code BackendRegistry} periodic refresh.
 */
@SpringBootApplication(scanBasePackages = {"net.blantz.airouter", "net.blantz.protocol"})
@EnableScheduling
@SuppressWarnings("PMD.UseUtilityClass")
public class AiRouterApplication {

  /** Required by Spring Boot. */
  public AiRouterApplication() {}

  /**
   * Launches the Spring Boot application.
   *
   * @param args command-line arguments forwarded to Spring Boot (e.g. {@code --server.port=9090})
   */
  public static void main(final String[] args) {
    SpringApplication.run(AiRouterApplication.class, args);
  }
}
