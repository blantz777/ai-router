package com.lantz.airouter;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.ComponentScan;

@SpringBootApplication
@ComponentScan(basePackages = {"com.lantz.airouter", "com.lantz.mcp"})
public class AiRouterApplication {
    public static void main(String[] args) {
        SpringApplication.run(AiRouterApplication.class, args);
    }
}
