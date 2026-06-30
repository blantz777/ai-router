package com.lantz.airouter.mealie;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("MealieService")
class MealieServiceTest {

  private WireMockServer wireMock;
  private MealieService service;

  @BeforeEach
  void setUp() {
    wireMock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    wireMock.start();

    MealieProperties props = new MealieProperties();
    props.setBaseUrl("http://localhost:" + wireMock.port());
    props.setToken("test-token");

    service = new MealieService(props, new ObjectMapper());
  }

  @AfterEach
  void tearDown() {
    wireMock.stop();
  }

  @Test
  @DisplayName("importFromUrl success returns slug with quotes stripped")
  void importFromUrlSuccess() throws Exception {
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes/create-from-url"))
            .willReturn(aResponse().withStatus(200).withBody("\"my-pasta\"")));

    String slug = service.importFromUrl("https://example.com/recipe");
    assertEquals("my-pasta", slug);
  }

  @Test
  @DisplayName("importFromUrl non-2xx throws RuntimeException")
  void importFromUrlNon2xx() {
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes/create-from-url"))
            .willReturn(aResponse().withStatus(400).withBody("bad request")));

    assertThrows(RuntimeException.class, () -> service.importFromUrl("https://example.com/r"));
  }

  @Test
  @DisplayName("saveRecipe success returns slug from create step")
  void saveRecipeSuccess() throws Exception {
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(201).withBody("\"pasta-carbonara\"")));
    wireMock.stubFor(
        patch(urlEqualTo("/api/recipes/pasta-carbonara"))
            .willReturn(aResponse().withStatus(200).withBody("{}")));

    String slug = service.saveRecipe("{\"name\":\"Pasta Carbonara\",\"description\":\"Creamy\"}");
    assertEquals("pasta-carbonara", slug);
  }

  @Test
  @DisplayName("saveRecipe create step non-2xx throws RuntimeException")
  void saveRecipeCreateNon2xx() {
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(500).withBody("server error")));

    assertThrows(RuntimeException.class, () -> service.saveRecipe("{\"name\":\"Pasta\"}"));
  }

  @Test
  @DisplayName("saveRecipe patch step non-2xx deletes stub and throws RuntimeException")
  void saveRecipePatchNon2xx() {
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(201).withBody("\"pasta\"")));
    wireMock.stubFor(
        patch(urlEqualTo("/api/recipes/pasta"))
            .willReturn(aResponse().withStatus(422).withBody("unprocessable")));
    wireMock.stubFor(
        delete(urlEqualTo("/api/recipes/pasta"))
            .willReturn(aResponse().withStatus(200).withBody("")));

    assertThrows(RuntimeException.class, () -> service.saveRecipe("{\"name\":\"Pasta\"}"));

    wireMock.verify(deleteRequestedFor(urlEqualTo("/api/recipes/pasta")));
  }

  @Test
  @DisplayName("saveRecipe with missing name throws IllegalArgumentException")
  void saveRecipeMissingName() {
    assertThrows(
        IllegalArgumentException.class,
        () -> service.saveRecipe("{\"description\":\"no name here\"}"));
  }

  @Test
  @DisplayName("saveRecipe with blank name throws IllegalArgumentException")
  void saveRecipeBlankName() {
    assertThrows(IllegalArgumentException.class, () -> service.saveRecipe("{\"name\":\"   \"}"));
  }

  @Test
  @DisplayName("saveRecipe rewrites recipeInstructions ids to valid UUIDs")
  void saveRecipeRewritesStepUuids() throws Exception {
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(201).withBody("\"pasta\"")));
    wireMock.stubFor(
        patch(urlEqualTo("/api/recipes/pasta"))
            .willReturn(aResponse().withStatus(200).withBody("{}")));

    String input =
        "{\"name\":\"Pasta\",\"recipeInstructions\":[{\"id\":\"step-1\",\"type\":\"HowToStep\",\"text\":\"Boil water.\"}]}";
    service.saveRecipe(input);

    wireMock.verify(
        patchRequestedFor(urlEqualTo("/api/recipes/pasta"))
            .withRequestBody(
                matchingJsonPath(
                    "$.recipeInstructions[0].id",
                    matching("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))));
  }

  @Test
  @DisplayName("saveRecipe PATCH body does not contain name or slug fields")
  void saveRecipePatchBodyExcludesNameAndSlug() throws Exception {
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(201).withBody("\"pasta\"")));
    wireMock.stubFor(
        patch(urlEqualTo("/api/recipes/pasta"))
            .willReturn(aResponse().withStatus(200).withBody("{}")));

    service.saveRecipe("{\"name\":\"Pasta\",\"slug\":\"pasta\",\"description\":\"Yum\"}");

    wireMock.verify(
        patchRequestedFor(urlEqualTo("/api/recipes/pasta"))
            .withRequestBody(notMatching(".*\"name\".*"))
            .withRequestBody(notMatching(".*\"slug\".*")));
  }

  @Test
  @DisplayName("saveRecipe handles recipe with no recipeInstructions field")
  void saveRecipeNoInstructions() throws Exception {
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(201).withBody("\"pasta\"")));
    wireMock.stubFor(
        patch(urlEqualTo("/api/recipes/pasta"))
            .willReturn(aResponse().withStatus(200).withBody("{}")));

    String slug = service.saveRecipe("{\"name\":\"Pasta\"}");
    assertEquals("pasta", slug);
  }

  @Test
  @DisplayName("toSlug converts name to lowercase hyphenated slug")
  void toSlugBasic() {
    assertEquals(
        "star-spangled-pork-carnitas", MealieService.toSlug("Star-Spangled Pork Carnitas"));
  }

  @Test
  @DisplayName("toSlug strips leading and trailing hyphens")
  void toSlugStripsEdgeHyphens() {
    assertEquals("pasta", MealieService.toSlug("  pasta  "));
  }
}
