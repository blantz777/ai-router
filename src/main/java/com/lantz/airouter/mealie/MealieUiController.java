package com.lantz.airouter.mealie;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
public class MealieUiController {

  @GetMapping({"/mealie", "/mealie/"})
  public String mealieIndex() {
    return "forward:/mealie/index.html";
  }
}
