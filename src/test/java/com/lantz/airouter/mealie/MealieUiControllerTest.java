package com.lantz.airouter.mealie;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("MealieUiController")
class MealieUiControllerTest {

  @Test
  @DisplayName("mealieIndex returns forward to /mealie/index.html")
  void mealieIndex() {
    assertEquals("forward:/mealie/index.html", new MealieUiController().mealieIndex());
  }
}
