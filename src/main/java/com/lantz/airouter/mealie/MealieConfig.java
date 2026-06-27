package com.lantz.airouter.mealie;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConditionalOnProperty(name = "mealie.enabled", havingValue = "true")
@EnableConfigurationProperties(MealieProperties.class)
public class MealieConfig {}
