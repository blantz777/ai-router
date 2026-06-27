package com.lantz.airouter.mealie;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
@ConditionalOnProperty(name = "mealie.enabled", havingValue = "true")
public class MealieUiController {

    @GetMapping({"/mealie", "/mealie/"})
    public String mealieIndex() {
        return "forward:/mealie/index.html";
    }
}
