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
        post(urlEqualTo("/api/recipes/create/url"))
            .willReturn(aResponse().withStatus(200).withBody("\"my-pasta\"")));

    String slug = service.importFromUrl("https://example.com/recipe");
    assertEquals("my-pasta", slug);
  }

  @Test
  @DisplayName("importFromUrl non-2xx throws RuntimeException")
  void importFromUrlNon2xx() {
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes/create/url"))
            .willReturn(aResponse().withStatus(400).withBody("bad request")));

    assertThrows(RuntimeException.class, () -> service.importFromUrl("https://example.com/r"));
  }

  // ── saveRecipe ─────────────────────────────────────────────────────────────

  /** Stub the pre-save search to return no conflicting recipes. */
  private void stubEmptySearch(String name) {
    wireMock.stubFor(
        get(urlPathEqualTo("/api/recipes"))
            .withQueryParam("search", equalTo(name))
            .willReturn(
                aResponse().withStatus(200).withBody("{\"items\":[],\"total\":0,\"page\":1}")));
  }

  /** Stub GET /api/recipes/{tempSlug} returning a recipe with a fixed UUID. */
  private void stubGetRecipe(String tempSlug) {
    wireMock.stubFor(
        get(urlEqualTo("/api/recipes/" + tempSlug))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody(
                        "{\"id\":\""
                            + RECIPE_UUID
                            + "\",\"name\":\"Temp\",\"slug\":\""
                            + tempSlug
                            + "\"}")));
  }

  /** Stub PATCH /api/recipes/{tempSlug} returning a renamed recipe with the real slug. */
  private void stubPatch(String tempSlug, String realSlug) {
    wireMock.stubFor(
        patch(urlEqualTo("/api/recipes/" + tempSlug))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody("{\"slug\":\"" + realSlug + "\",\"name\":\"Pasta Carbonara\"}")));
  }

  @Test
  @DisplayName("saveRecipe creates stub with temp name, PATCHes real name, returns final slug")
  void saveRecipeSuccess() throws Exception {
    stubEmptySearch("Pasta Carbonara");
    // Match any POST to /api/recipes (temp name contains a sequence number)
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(201).withBody("\"tmp-1-pasta-carbonara\"")));
    stubGetRecipe("tmp-1-pasta-carbonara");
    stubPatch("tmp-1-pasta-carbonara", "pasta-carbonara");

    MealieService.SavedRecipe saved =
        service.saveRecipe("{\"name\":\"Pasta Carbonara\",\"description\":\"Creamy\"}");
    assertEquals("pasta-carbonara", saved.slug());
  }

  @Test
  @DisplayName("saveRecipe POST body uses temp name not the real name")
  void saveRecipePostUsesTempName() throws Exception {
    stubEmptySearch("Pasta");
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(201).withBody("\"tmp-2-pasta\"")));
    stubGetRecipe("tmp-2-pasta");
    stubPatch("tmp-2-pasta", "pasta");

    service.saveRecipe("{\"name\":\"Pasta\"}");

    // POST body must start with "tmp-" and contain the real name
    wireMock.verify(
        postRequestedFor(urlEqualTo("/api/recipes"))
            .withRequestBody(matchingJsonPath("$.name", matching("tmp-\\d+-Pasta"))));
  }

  @Test
  @DisplayName("saveRecipe PATCH body includes the real name")
  void saveRecipePatchBodyIncludesRealName() throws Exception {
    stubEmptySearch("Pasta");
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(201).withBody("\"tmp-3-pasta\"")));
    stubGetRecipe("tmp-3-pasta");
    stubPatch("tmp-3-pasta", "pasta");

    service.saveRecipe("{\"name\":\"Pasta\",\"description\":\"Yum\"}");

    wireMock.verify(
        patchRequestedFor(urlEqualTo("/api/recipes/tmp-3-pasta"))
            .withRequestBody(matchingJsonPath("$.name", equalTo("Pasta"))));
  }

  @Test
  @DisplayName("saveRecipe PATCH body includes the recipe UUID")
  void saveRecipePatchBodyIncludesId() throws Exception {
    stubEmptySearch("Pasta");
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(201).withBody("\"tmp-4-pasta\"")));
    stubGetRecipe("tmp-4-pasta");
    stubPatch("tmp-4-pasta", "pasta");

    service.saveRecipe("{\"name\":\"Pasta\",\"description\":\"Yum\"}");

    wireMock.verify(
        patchRequestedFor(urlEqualTo("/api/recipes/tmp-4-pasta"))
            .withRequestBody(matchingJsonPath("$.id", equalTo(RECIPE_UUID))));
  }

  @Test
  @DisplayName("saveRecipe PATCH body does not contain slug field")
  void saveRecipePatchBodyExcludesSlug() throws Exception {
    stubEmptySearch("Pasta");
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(201).withBody("\"tmp-5-pasta\"")));
    stubGetRecipe("tmp-5-pasta");
    stubPatch("tmp-5-pasta", "pasta");

    service.saveRecipe("{\"name\":\"Pasta\",\"slug\":\"pasta\",\"description\":\"Yum\"}");

    wireMock.verify(
        patchRequestedFor(urlEqualTo("/api/recipes/tmp-5-pasta"))
            .withRequestBody(notMatching(".*\"slug\".*")));
  }

  @Test
  @DisplayName("saveRecipe keeps existing recipes and saves under the next free name")
  void saveRecipeRenamesWhenNameTaken() throws Exception {
    wireMock.stubFor(
        get(urlPathEqualTo("/api/recipes"))
            .withQueryParam("search", equalTo("Pasta"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody(
                        "{\"items\":["
                            + "{\"name\":\"Pasta\",\"slug\":\"pasta\"},"
                            + "{\"name\":\"pasta (2)\",\"slug\":\"pasta-2\"}"
                            + "],\"total\":2,\"page\":1}")));
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(201).withBody("\"tmp-6-pasta-3\"")));
    stubGetRecipe("tmp-6-pasta-3");
    stubPatch("tmp-6-pasta-3", "pasta-3");

    MealieService.SavedRecipe saved = service.saveRecipe("{\"name\":\" Pasta \"}");

    assertEquals("pasta-3", saved.slug());
    assertEquals("Pasta (3)", saved.name());
    wireMock.verify(0, deleteRequestedFor(anyUrl()));
    wireMock.verify(
        patchRequestedFor(urlEqualTo("/api/recipes/tmp-6-pasta-3"))
            .withRequestBody(matchingJsonPath("$.name", equalTo("Pasta (3)"))));
  }

  @Test
  @DisplayName("saveRecipe keeps the name when only similar names exist")
  void saveRecipeKeepsNameWhenOnlySimilar() throws Exception {
    wireMock.stubFor(
        get(urlPathEqualTo("/api/recipes"))
            .withQueryParam("search", equalTo("Pasta"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody(
                        "{\"items\":["
                            + "{\"name\":\"Pasta Primavera\",\"slug\":\"pasta-primavera\"},"
                            + "\"not-a-map\",{\"name\":42}"
                            + "],\"total\":3,\"page\":1}")));
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(201).withBody("\"tmp-7-pasta\"")));
    stubGetRecipe("tmp-7-pasta");
    stubPatch("tmp-7-pasta", "pasta");

    assertEquals("Pasta", service.saveRecipe("{\"name\":\"Pasta\"}").name());
    wireMock.verify(0, deleteRequestedFor(anyUrl()));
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
  @DisplayName("saveRecipe PATCH step non-2xx deletes temp stub and throws")
  void saveRecipePatchNon2xx() {
    stubEmptySearch("Pasta");
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(201).withBody("\"tmp-8-pasta\"")));
    stubGetRecipe("tmp-8-pasta");
    wireMock.stubFor(
        patch(urlEqualTo("/api/recipes/tmp-8-pasta"))
            .willReturn(aResponse().withStatus(400).withBody("{\"detail\":\"error\"}")));
    wireMock.stubFor(
        delete(urlEqualTo("/api/recipes/tmp-8-pasta"))
            .willReturn(aResponse().withStatus(200).withBody("")));

    assertThrows(RuntimeException.class, () -> service.saveRecipe("{\"name\":\"Pasta\"}"));

    wireMock.verify(deleteRequestedFor(urlEqualTo("/api/recipes/tmp-8-pasta")));
  }

  @Test
  @DisplayName("saveRecipe falls back to toSlug when PATCH response has no slug field")
  void saveRecipeFallsBackToToSlug() throws Exception {
    stubEmptySearch("Pasta");
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(201).withBody("\"tmp-9-pasta\"")));
    stubGetRecipe("tmp-9-pasta");
    wireMock.stubFor(
        patch(urlEqualTo("/api/recipes/tmp-9-pasta"))
            .willReturn(aResponse().withStatus(200).withBody("{}")));

    MealieService.SavedRecipe saved = service.saveRecipe("{\"name\":\"Pasta\"}");
    assertEquals("pasta", saved.slug());
  }

  @Test
  @DisplayName("saveRecipe falls back to toSlug when PATCH response slug is blank")
  void saveRecipeFallsBackToToSlugWhenBlank() throws Exception {
    stubEmptySearch("Pasta");
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(201).withBody("\"tmp-9b-pasta\"")));
    stubGetRecipe("tmp-9b-pasta");
    wireMock.stubFor(
        patch(urlEqualTo("/api/recipes/tmp-9b-pasta"))
            .willReturn(aResponse().withStatus(200).withBody("{\"slug\":\"   \"}")));

    MealieService.SavedRecipe saved = service.saveRecipe("{\"name\":\"Pasta\"}");
    assertEquals("pasta", saved.slug());
  }

  @Test
  @DisplayName("saveRecipe proceeds when fetchRecipeId returns 4xx (id omitted from PATCH)")
  void saveRecipeFetchIdFails() throws Exception {
    stubEmptySearch("Pasta");
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(201).withBody("\"tmp-10-pasta\"")));
    wireMock.stubFor(
        get(urlEqualTo("/api/recipes/tmp-10-pasta"))
            .willReturn(aResponse().withStatus(404).withBody("not found")));
    stubPatch("tmp-10-pasta", "pasta");

    MealieService.SavedRecipe saved = service.saveRecipe("{\"name\":\"Pasta\"}");
    assertEquals("pasta", saved.slug());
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
            .willReturn(aResponse().withStatus(201).withBody("\"tmp-11-pasta\"")));
    stubGetRecipe("tmp-11-pasta");
    stubPatch("tmp-11-pasta", "pasta");

    String input =
        "{\"name\":\"Pasta\",\"recipeInstructions\":[{\"id\":\"step-1\",\"type\":\"HowToStep\",\"text\":\"Boil water.\"}]}";
    service.saveRecipe(input);

    wireMock.verify(
        patchRequestedFor(urlEqualTo("/api/recipes/tmp-11-pasta"))
            .withRequestBody(
                matchingJsonPath(
                    "$.recipeInstructions[0].id",
                    matching("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))));
  }

  // ── existingNames / uniqueName ─────────────────────────────────────────────

  @Test
  @DisplayName("existingNames returns an empty set when the search fails")
  void existingNamesSearchError() {
    wireMock.stubFor(
        get(urlPathEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(500).withBody("error")));

    assertTrue(service.existingNames("Anything").isEmpty());
  }

  @Test
  @DisplayName("existingNames handles null or non-list items")
  void existingNamesOddItems() {
    wireMock.stubFor(
        get(urlPathEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(200).withBody("{\"items\":null,\"total\":0}")));
    assertTrue(service.existingNames("Pasta").isEmpty());

    wireMock.stubFor(
        get(urlPathEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(200).withBody("{\"items\":42,\"total\":0}")));
    assertTrue(service.existingNames("Pasta").isEmpty());
  }

  @Test
  @DisplayName("existingNames returns an empty set on unparseable responses")
  void existingNamesBadJson() {
    wireMock.stubFor(
        get(urlPathEqualTo("/api/recipes")).willReturn(aResponse().withStatus(200).withBody("<")));
    assertTrue(service.existingNames("Pasta").isEmpty());
  }

  @Test
  @DisplayName("uniqueName returns the name, or the first free numbered variant")
  void uniqueName() {
    assertEquals("Pasta", MealieService.uniqueName("Pasta", java.util.Set.of("soup")));
    assertEquals("Pasta (2)", MealieService.uniqueName("Pasta", java.util.Set.of("pasta")));
    assertEquals(
        "Pasta (4)",
        MealieService.uniqueName("Pasta", java.util.Set.of("pasta", "pasta (2)", "pasta (3)")));
  }

  @Test
  @DisplayName("saveRecipe with a non-string name throws IllegalArgumentException")
  void saveRecipeNonStringName() {
    assertThrows(IllegalArgumentException.class, () -> service.saveRecipe("{\"name\":42}"));
  }

  @Test
  @DisplayName("saveRecipe omits id when fetchRecipeId gets a non-String id")
  void fetchRecipeIdNonStringId() throws Exception {
    stubEmptySearch("Pasta");
    wireMock.stubFor(
        post(urlEqualTo("/api/recipes"))
            .willReturn(aResponse().withStatus(201).withBody("\"tmp-20-pasta\"")));
    // Return recipe with numeric id — fetchRecipeId should return null gracefully
    wireMock.stubFor(
        get(urlEqualTo("/api/recipes/tmp-20-pasta"))
            .willReturn(
                aResponse().withStatus(200).withBody("{\"id\":42,\"slug\":\"tmp-20-pasta\"}")));
    stubPatch("tmp-20-pasta", "pasta");

    MealieService.SavedRecipe saved = service.saveRecipe("{\"name\":\"Pasta\"}");
    assertEquals("pasta", saved.slug());

    // PATCH body must NOT contain an id field when fetchRecipeId returned null
    wireMock.verify(
        patchRequestedFor(urlEqualTo("/api/recipes/tmp-20-pasta"))
            .withRequestBody(notMatching(".*\"id\".*")));
  }

  // ── buildPatchBody ─────────────────────────────────────────────────────────

  @Test
  @DisplayName("buildPatchBody keeps name, strips slug/category/tags/tools, rewrites step UUIDs")
  void buildPatchBodyStripsProblematicFields() throws Exception {
    String input =
        "{\"name\":\"Pasta\",\"slug\":\"pasta\","
            + "\"recipeCategory\":[{\"id\":\"abc\",\"name\":\"main course\"}],"
            + "\"tags\":[{\"id\":\"def\",\"name\":\"pork\"}],"
            + "\"tools\":[{\"id\":\"ghi\",\"name\":\"skillet\"}],"
            + "\"recipeInstructions\":[{\"id\":\"step-1\",\"text\":\"Boil.\"}]}";
    String result = service.buildPatchBody(input, null);

    assertTrue(result.contains("\"name\":\"Pasta\""));
    assertFalse(result.contains("\"slug\""));
    assertFalse(result.contains("\"recipeCategory\""));
    assertFalse(result.contains("\"tags\""));
    assertFalse(result.contains("\"tools\""));
    assertTrue(result.contains("\"text\":\"Boil.\""));
  }

  @Test
  @DisplayName("buildPatchBody skips non-Map entries in recipeInstructions")
  void buildPatchBodySkipsNonMapSteps() throws Exception {
    String input =
        "{\"name\":\"Pasta\",\"recipeInstructions\":[\"not-a-map\",{\"id\":\"step-1\",\"text\":\"Boil.\"}]}";
    String result = service.buildPatchBody(input, null);

    assertTrue(result.contains("\"text\":\"Boil.\""));
  }

  @Test
  @DisplayName("buildPatchBody includes id when provided")
  void buildPatchBodyIncludesId() throws Exception {
    String result = service.buildPatchBody("{\"name\":\"Pasta\"}", RECIPE_UUID);

    assertTrue(result.contains("\"id\":\"" + RECIPE_UUID + "\""));
  }

  @Test
  @DisplayName("buildPatchBody omits id key when null")
  void buildPatchBodyNullId() throws Exception {
    String result = service.buildPatchBody("{\"name\":\"Pasta\"}", null);

    assertFalse(result.contains("\"id\""));
  }

  // ── uploadRecipeImage ──────────────────────────────────────────────────────

  @Test
  @DisplayName("uploadRecipeImage success sends multipart PUT to Mealie")
  void uploadRecipeImageSuccess() throws Exception {
    wireMock.stubFor(
        put(urlEqualTo("/api/recipes/pasta/image"))
            .willReturn(aResponse().withStatus(200).withBody("{}")));

    service.uploadRecipeImage("pasta", new byte[] {1, 2, 3});

    wireMock.verify(
        putRequestedFor(urlEqualTo("/api/recipes/pasta/image"))
            .withHeader("Content-Type", containing("multipart/form-data")));
  }

  @Test
  @DisplayName("uploadRecipeImage non-2xx throws RuntimeException")
  void uploadRecipeImageNon2xx() {
    wireMock.stubFor(
        put(urlEqualTo("/api/recipes/pasta/image"))
            .willReturn(aResponse().withStatus(422).withBody("error")));

    assertThrows(
        RuntimeException.class, () -> service.uploadRecipeImage("pasta", new byte[] {1, 2, 3}));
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
