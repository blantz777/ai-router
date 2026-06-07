package com.lantz.airouter;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Spring Boot entry point for the AI Router application.
 *
 * <p>Starts the embedded Tomcat server and initialises the full Spring context,
 * including agent beans, memory providers, MCP tool registry, and all protocol
 * controllers (Anthropic, OpenAI, Ollama, Gemini).</p>
 *
 * <p>{@link EnableScheduling} enables the {@code BackendRegistry} periodic refresh.</p>
 */
@SpringBootApplication(scanBasePackages = {"com.lantz.airouter", "com.lantz.protocol"})
@EnableScheduling
public class AiRouterApplication {
    public static void main(String[] args) {
        SpringApplication.run(AiRouterApplication.class, args);
    }
}
