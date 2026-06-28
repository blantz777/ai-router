package com.lantz.airouter.mealie;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("MealieConfig")
class MealieConfigTest {

  @Test
  @DisplayName("can be instantiated")
  void instantiation() {
    assertNotNull(new MealieConfig());
  }
}
