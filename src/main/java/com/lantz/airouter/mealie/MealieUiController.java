package com.lantz.airouter.mealie;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/** Serves the Mealie recipe-import single-page UI bundled under {@code /mealie/index.html}. */
@Controller
public class MealieUiController {

  /** Creates the controller; it holds no state beyond its request mappings. */
  public MealieUiController() {}

  /**
   * Forwards {@code /mealie} and {@code /mealie/} to the bundled single-page UI.
   *
   * @return a Spring MVC forward directive to {@code /mealie/index.html}
   */
  @GetMapping({"/mealie", "/mealie/"})
  public String mealieIndex() {
    return "forward:/mealie/index.html";
  }
}
