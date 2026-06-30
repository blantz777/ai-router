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

  private static final String RECIPE_UUID = "11111111-2222-3333-4444-555555555555";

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

  // ── importFromUrl ──────────────────────────────────────────────────────────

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

  // ── saveRecipe ─────────────────────────────────────────────────────────────

  private void stubEmptySearch(String name) {
    wireMock.stubFor(
        get(urlPathEqualTo("/api/recipes"))
            .withQueryParam("search", equalTo(name))
            .willReturn(
                aResponse().withStatus(200).withBody("{\"items\":[],\"total\":0,\"page\":1}")));
  }

  private void stubGetRecipe(String slug) {
    wireMock.stubFor(
        get(urlEqualTo("/api/recipes/" + slug))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody(
                        "{\"id\":\""
                            + RECIPE_UUID
                            + "\",\"name\":\"Pasta\",\"slug\":\""
                            + slug
                            + "\"}")));
  }

  @Test
  @DisplayName("saveRecipe success: cleanup, create stub, fetch id, PATCH, return slug")
  void saveRecipeSuccess() throws Exception {
    stubEmptySearch("Pasta Carbonara");
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(201).withBody("\"pasta-carbonara\"")));
    stubGetRecipe("pasta-carbonara");
    wireMock.stubFor(
        patch(urlEqualTo("/api/recipes/pasta-carbonara"))
            .willReturn(aResponse().withStatus(200).withBody("{}")));

    String slug = service.saveRecipe("{\"name\":\"Pasta Carbonara\",\"description\":\"Creamy\"}");
    assertEquals("pasta-carbonara", slug);
  }

  @Test
  @DisplayName("saveRecipe PATCH body includes the recipe id from fetchRecipeId")
  void saveRecipePatchBodyIncludesId() throws Exception {
    stubEmptySearch("Pasta");
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(201).withBody("\"pasta\"")));
    stubGetRecipe("pasta");
    wireMock.stubFor(
        patch(urlEqualTo("/api/recipes/pasta"))
            .willReturn(aResponse().withStatus(200).withBody("{}")));

    service.saveRecipe("{\"name\":\"Pasta\",\"description\":\"Yum\"}");

    wireMock.verify(
        patchRequestedFor(urlEqualTo("/api/recipes/pasta"))
            .withRequestBody(matchingJsonPath("$.id", equalTo(RECIPE_UUID))));
  }

  @Test
  @DisplayName("saveRecipe deletes existing recipes with matching name before creating")
  void saveRecipeDeletesExisting() throws Exception {
    wireMock.stubFor(
        get(urlPathEqualTo("/api/recipes"))
            .withQueryParam("search", equalTo("Pasta"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody(
                        "{\"items\":["
                            + "{\"name\":\"Pasta\",\"slug\":\"pasta\"},"
                            + "{\"name\":\"Pasta\",\"slug\":\"pasta-2\"}"
                            + "],\"total\":2,\"page\":1}")));
    wireMock.stubFor(
        delete(urlEqualTo("/api/recipes/pasta"))
            .willReturn(aResponse().withStatus(200).withBody("")));
    wireMock.stubFor(
        delete(urlEqualTo("/api/recipes/pasta-2"))
            .willReturn(aResponse().withStatus(200).withBody("")));
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(201).withBody("\"pasta\"")));
    stubGetRecipe("pasta");
    wireMock.stubFor(
        patch(urlEqualTo("/api/recipes/pasta"))
            .willReturn(aResponse().withStatus(200).withBody("{}")));

    service.saveRecipe("{\"name\":\"Pasta\"}");

    wireMock.verify(deleteRequestedFor(urlEqualTo("/api/recipes/pasta")));
    wireMock.verify(deleteRequestedFor(urlEqualTo("/api/recipes/pasta-2")));
  }

  @Test
  @DisplayName("saveRecipe skips items whose name does not match exactly (case-insensitive)")
  void saveRecipeSkipsNonMatchingItems() throws Exception {
    wireMock.stubFor(
        get(urlPathEqualTo("/api/recipes"))
            .withQueryParam("search", equalTo("Pasta"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody(
                        "{\"items\":["
                            + "{\"name\":\"Pasta Primavera\",\"slug\":\"pasta-primavera\"}"
                            + "],\"total\":1,\"page\":1}")));
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(201).withBody("\"pasta\"")));
    stubGetRecipe("pasta");
    wireMock.stubFor(
        patch(urlEqualTo("/api/recipes/pasta"))
            .willReturn(aResponse().withStatus(200).withBody("{}")));

    service.saveRecipe("{\"name\":\"Pasta\"}");

    wireMock.verify(0, deleteRequestedFor(urlEqualTo("/api/recipes/pasta-primavera")));
  }

  @Test
  @DisplayName("saveRecipe create step non-2xx throws RuntimeException")
  void saveRecipeCreateNon2xx() {
    stubEmptySearch("Pasta");
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(500).withBody("server error")));

    assertThrows(RuntimeException.class, () -> service.saveRecipe("{\"name\":\"Pasta\"}"));
  }

  @Test
  @DisplayName("saveRecipe patch step non-2xx deletes stub and throws RuntimeException")
  void saveRecipePatchNon2xx() {
    stubEmptySearch("Pasta");
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(201).withBody("\"pasta\"")));
    stubGetRecipe("pasta");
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
  @DisplayName("saveRecipe proceeds when fetchRecipeId returns 4xx (id will be null in PATCH)")
  void saveRecipeFetchIdFails() throws Exception {
    stubEmptySearch("Pasta");
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(201).withBody("\"pasta\"")));
    wireMock.stubFor(
        get(urlEqualTo("/api/recipes/pasta"))
            .willReturn(aResponse().withStatus(404).withBody("not found")));
    wireMock.stubFor(
        patch(urlEqualTo("/api/recipes/pasta"))
            .willReturn(aResponse().withStatus(200).withBody("{}")));

    String slug = service.saveRecipe("{\"name\":\"Pasta\"}");
    assertEquals("pasta", slug);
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
    stubEmptySearch("Pasta");
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(201).withBody("\"pasta\"")));
    stubGetRecipe("pasta");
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
    stubEmptySearch("Pasta");
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(201).withBody("\"pasta\"")));
    stubGetRecipe("pasta");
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
    stubEmptySearch("Pasta");
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(201).withBody("\"pasta\"")));
    stubGetRecipe("pasta");
    wireMock.stubFor(
        patch(urlEqualTo("/api/recipes/pasta"))
            .willReturn(aResponse().withStatus(200).withBody("{}")));

    String slug = service.saveRecipe("{\"name\":\"Pasta\"}");
    assertEquals("pasta", slug);
  }

  // ── deleteExistingByName ───────────────────────────────────────────────────

  @Test
  @DisplayName("deleteExistingByName swallows search errors gracefully")
  void deleteExistingByNameSearchError() {
    wireMock.stubFor(
        get(urlPathEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(500).withBody("error")));

    assertDoesNotThrow(() -> service.deleteExistingByName("Anything"));
  }

  @Test
  @DisplayName("deleteExistingByName handles response with null items field")
  void deleteExistingByNameNullItems() {
    wireMock.stubFor(
        get(urlPathEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(200).withBody("{\"items\":null,\"total\":0}")));

    assertDoesNotThrow(() -> service.deleteExistingByName("Pasta"));
  }

  @Test
  @DisplayName("deleteExistingByName skips non-Map entries in the items list")
  void deleteExistingByNameSkipsNonMapItems() {
    wireMock.stubFor(
        get(urlPathEqualTo("/api/recipes"))
            .willReturn(
                aResponse().withStatus(200).withBody("{\"items\":[\"not-a-map\"],\"total\":1}")));

    assertDoesNotThrow(() -> service.deleteExistingByName("Pasta"));
    wireMock.verify(0, deleteRequestedFor(anyUrl()));
  }

  // ── buildPatchBody ─────────────────────────────────────────────────────────

  @Test
  @DisplayName("buildPatchBody skips non-Map entries in recipeInstructions")
  void buildPatchBodySkipsNonMapSteps() throws Exception {
    String input =
        "{\"name\":\"Pasta\",\"recipeInstructions\":[\"not-a-map\",{\"id\":\"step-1\",\"text\":\"Boil.\"}]}";
    String result = service.buildPatchBody(input, null);

    assertFalse(result.contains("\"name\""));
    assertTrue(result.contains("\"text\":\"Boil.\""));
  }

  @Test
  @DisplayName("buildPatchBody includes id when provided")
  void buildPatchBodyIncludesId() throws Exception {
    String result =
        service.buildPatchBody("{\"name\":\"Pasta\",\"description\":\"Yum\"}", RECIPE_UUID);

    assertTrue(result.contains("\"id\":\"" + RECIPE_UUID + "\""));
    assertFalse(result.contains("\"name\""));
  }

  @Test
  @DisplayName("buildPatchBody omits id key when null")
  void buildPatchBodyNullId() throws Exception {
    String result = service.buildPatchBody("{\"name\":\"Pasta\"}", null);

    assertFalse(result.contains("\"id\""));
  }

  // ── toSlug ─────────────────────────────────────────────────────────────────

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
