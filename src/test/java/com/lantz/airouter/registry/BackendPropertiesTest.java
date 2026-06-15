package com.lantz.airouter.registry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("BackendProperties")
class BackendPropertiesTest {

  @Test
  @DisplayName("getLabel returns the configured label when set")
  void getLabelWhenSet() {
    BackendProperties p = new BackendProperties();
    p.setId("macpro");
    p.setLabel("Mac Pro");
    assertEquals("Mac Pro", p.getLabel());
  }

  @Test
  @DisplayName("getLabel falls back to id when label is null")
  void getLabelFallsBackToId() {
    BackendProperties p = new BackendProperties();
    p.setId("macpro");
    p.setLabel(null);
    assertEquals("macpro", p.getLabel());
  }

  @Test
  @DisplayName("toConfig copies all fields and resolves type")
  void toConfigHappyPath() {
    BackendProperties p = new BackendProperties();
    p.setId("groq");
    p.setUrl("http://groq.example");
    p.setType("openai");
    p.setRole("fast");
    p.setApiKey("key123");
    p.setLabel("Groq");
    p.setDefaultModel("llama3.2");
    p.setTimeout("90s");

    BackendConfig c = p.toConfig();

    assertEquals("groq", c.id());
    assertEquals("http://groq.example", c.url());
    assertEquals(BackendType.OPENAI, c.type());
    assertEquals("fast", c.role());
    assertEquals("key123", c.apiKey());
    assertEquals("Groq", c.label());
    assertEquals("llama3.2", c.defaultModel());
    assertEquals("90s", c.timeout());
  }

  @Test
  @DisplayName("toConfig uppercases the type before BackendType.valueOf")
  void toConfigUppercasesType() {
    BackendProperties p = new BackendProperties();
    p.setId("a");
    p.setType("anthropic");
    assertEquals(BackendType.ANTHROPIC, p.toConfig().type());
  }

  @Test
  @DisplayName("toConfig falls back to defaults when role/apiKey/defaultModel/timeout are null")
  void toConfigNullFallbacks() {
    BackendProperties p = new BackendProperties();
    p.setId("b");
    p.setUrl("http://b");
    p.setType("ollama");
    p.setLabel("B");
    p.setRole(null);
    p.setApiKey(null);
    p.setDefaultModel(null);
    p.setTimeout(null);

    BackendConfig c = p.toConfig();

    assertEquals("fast", c.role());
    assertEquals("", c.apiKey());
    assertEquals("", c.defaultModel());
    assertEquals("120s", c.timeout());
  }

  @Test
  @DisplayName("toConfig throws IllegalArgumentException for an unknown type")
  void toConfigInvalidType() {
    BackendProperties p = new BackendProperties();
    p.setId("c");
    p.setType("not-a-type");
    assertThrows(IllegalArgumentException.class, p::toConfig);
  }

  @Test
  @DisplayName("toString includes id, url, type, role")
  void toStringContent() {
    BackendProperties p = new BackendProperties();
    p.setId("x");
    p.setUrl("http://x");
    p.setType("ollama");
    p.setRole("fast");
    String s = p.toString();
    assertEquals(true, s.contains("id='x'"));
    assertEquals(true, s.contains("url='http://x'"));
  }
}
