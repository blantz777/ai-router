package com.lantz.protocol.gemini;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("GeminiAdapter")
class GeminiAdapterTest {

    private GeminiAdapter adapter;

    @BeforeEach
    void setUp() {
        adapter = new GeminiAdapter();
    }

    @Test
    @DisplayName("toPrompt joins all parts from all contents with newline")
    void toPromptJoinsParts() {
        GeminiRequest req = new GeminiRequest(List.of(
                new GeminiRequest.GeminiContent("user", List.of(
                        new GeminiRequest.GeminiContent.Part("hello"),
                        new GeminiRequest.GeminiContent.Part("world")
                ))
        ), null);
        assertEquals("hello\nworld", adapter.toPrompt(req));
    }

    @Test
    @DisplayName("toPrompt joins parts across multiple contents")
    void toPromptMultipleContents() {
        GeminiRequest req = new GeminiRequest(List.of(
                new GeminiRequest.GeminiContent("user", List.of(
                        new GeminiRequest.GeminiContent.Part("first")
                )),
                new GeminiRequest.GeminiContent("model", List.of(
                        new GeminiRequest.GeminiContent.Part("second")
                ))
        ), null);
        assertEquals("first\nsecond", adapter.toPrompt(req));
    }

    @Test
    @DisplayName("toPrompt returns single part without newline")
    void toPromptSinglePart() {
        GeminiRequest req = new GeminiRequest(List.of(
                new GeminiRequest.GeminiContent("user", List.of(
                        new GeminiRequest.GeminiContent.Part("only part")
                ))
        ), null);
        assertEquals("only part", adapter.toPrompt(req));
    }

    @Test
    @DisplayName("toPrompt with generationConfig object (exercises GenerationConfig constructor)")
    void toPromptWithGenerationConfig() {
        GeminiRequest.GenerationConfig config = new GeminiRequest.GenerationConfig(0.7, 512);
        GeminiRequest req = new GeminiRequest(List.of(
                new GeminiRequest.GeminiContent("user", List.of(
                        new GeminiRequest.GeminiContent.Part("hello")
                ))
        ), config);
        assertEquals("hello", adapter.toPrompt(req));
        assertEquals(0.7, config.temperature());
        assertEquals(512, config.maxOutputTokens());
    }

    @Test
    @DisplayName("toResponse wraps text in a GeminiResponse with STOP reason")
    void toResponseWrapsText() {
        GeminiResponse response = adapter.toResponse("my reply");
        assertAll(
                () -> assertEquals(1, response.candidates().size()),
                () -> assertEquals("STOP", response.candidates().get(0).finishReason()),
                () -> assertEquals("model", response.candidates().get(0).content().role()),
                () -> assertEquals(1, response.candidates().get(0).content().parts().size()),
                () -> assertEquals("my reply", response.candidates().get(0).content().parts().get(0).text())
        );
    }
}
