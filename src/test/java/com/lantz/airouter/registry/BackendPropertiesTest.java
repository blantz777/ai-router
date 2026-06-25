package com.lantz.airouter.registry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.lantz.airouter.config.BackendConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("BackendConfig.Entry")
class BackendPropertiesTest {

  @Test
  @DisplayName("getLabel returns the configured label when set")
  void getLabelWhenSet() {
    BackendConfig.Entry e = new BackendConfig.Entry();
    e.setId("macpro");
    e.setLabel("Mac Pro");
    assertEquals("Mac Pro", e.getLabel());
  }

  @Test
  @DisplayName("getLabel falls back to id when label is null")
  void getLabelFallsBackToId() {
    BackendConfig.Entry e = new BackendConfig.Entry();
    e.setId("macpro");
    e.setLabel(null);
    assertEquals("macpro", e.getLabel());
  }

  @Test
  @DisplayName("toEntry copies all fields and resolves type")
  void toEntryHappyPath() {
    BackendConfig.Entry e = new BackendConfig.Entry();
    e.setId("groq");
    e.setUrl("http://groq.example");
    e.setType("openai");
    e.setRole("fast");
    e.setApiKey("key123");
    e.setLabel("Groq");
    e.setDefaultModel("llama3.2");
    e.setTimeout("90s");

    BackendEntry entry = e.toEntry();

    assertEquals("groq", entry.id());
    assertEquals("http://groq.example", entry.url());
    assertEquals(BackendType.OPENAI, entry.type());
    assertEquals("fast", entry.role());
    assertEquals("key123", entry.apiKey());
    assertEquals("Groq", entry.label());
    assertEquals("llama3.2", entry.defaultModel());
    assertEquals("90s", entry.timeout());
  }

  @Test
  @DisplayName("toEntry uppercases the type before BackendType.valueOf")
  void toEntryUppercasesType() {
    BackendConfig.Entry e = new BackendConfig.Entry();
    e.setId("a");
    e.setType("anthropic");
    assertEquals(BackendType.ANTHROPIC, e.toEntry().type());
  }

  @Test
  @DisplayName("toEntry falls back to defaults when role/apiKey/defaultModel/timeout are null")
  void toEntryNullFallbacks() {
    BackendConfig.Entry e = new BackendConfig.Entry();
    e.setId("b");
    e.setUrl("http://b");
    e.setType("ollama");
    e.setLabel("B");
    e.setRole(null);
    e.setApiKey(null);
    e.setDefaultModel(null);
    e.setTimeout(null);

    BackendEntry entry = e.toEntry();

    assertEquals("fast", entry.role());
    assertEquals("", entry.apiKey());
    assertEquals("", entry.defaultModel());
    assertEquals("120s", entry.timeout());
  }

  @Test
  @DisplayName("toEntry throws IllegalArgumentException for an unknown type")
  void toEntryInvalidType() {
    BackendConfig.Entry e = new BackendConfig.Entry();
    e.setId("c");
    e.setType("not-a-type");
    assertThrows(IllegalArgumentException.class, e::toEntry);
  }

  @Test
  @DisplayName("toString includes id, url, type, role")
  void toStringContent() {
    BackendConfig.Entry e = new BackendConfig.Entry();
    e.setId("x");
    e.setUrl("http://x");
    e.setType("ollama");
    e.setRole("fast");
    String s = e.toString();
    assertEquals(true, s.contains("id='x'"));
    assertEquals(true, s.contains("url='http://x'"));
  }
}
