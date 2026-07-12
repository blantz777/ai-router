package com.lantz.airouter.mealie;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Enables {@link MealieProperties} binding for the {@code mealie.*} configuration block that drives
 * the Mealie recipe-import integration.
 */
@Configuration
@EnableConfigurationProperties(MealieProperties.class)
public class MealieConfig {

  /** Creates the config; Spring uses it only to activate {@link MealieProperties} binding. */
  public MealieConfig() {}
}
