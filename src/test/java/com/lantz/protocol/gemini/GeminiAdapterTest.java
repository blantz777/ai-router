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
        ), null, null);
        assertEquals("hello\nworld", adapter.toPrompt(req));
    }

    @Test
    @DisplayName("toPrompt uses only the last user turn (skips history)")
    void toPromptMultipleContents() {
        GeminiRequest req = new GeminiRequest(List.of(
                new GeminiRequest.GeminiContent("user", List.of(
                        new GeminiRequest.GeminiContent.Part("earlier turn")
                )),
                new GeminiRequest.GeminiContent("model", List.of(
                        new GeminiRequest.GeminiContent.Part("model reply")
                )),
                new GeminiRequest.GeminiContent("user", List.of(
                        new GeminiRequest.GeminiContent.Part("current message")
                ))
        ), null, null);
        assertEquals("current message", adapter.toPrompt(req));
    }

    @Test
    @DisplayName("toPrompt returns single part without newline")
    void toPromptSinglePart() {
        GeminiRequest req = new GeminiRequest(List.of(
                new GeminiRequest.GeminiContent("user", List.of(
                        new GeminiRequest.GeminiContent.Part("only part")
                ))
        ), null, null);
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
        ), config, null);
        assertEquals("hello", adapter.toPrompt(req));
        assertEquals(0.7, config.temperature());
        assertEquals(512, config.maxOutputTokens());
    }

    @Test
    @DisplayName("toPrompt strips <session_context> blocks injected by Gemini CLI")
    void toPromptStripsSessionContext() {
        String raw = "<session_context>\nfile tree...\n</session_context>\nhello";
        GeminiRequest req = new GeminiRequest(List.of(
                new GeminiRequest.GeminiContent("user", List.of(
                        new GeminiRequest.GeminiContent.Part(raw)
                ))
        ), null, null);
        assertEquals("hello", adapter.toPrompt(req));
    }

    @Test
    @DisplayName("toPrompt prepends systemInstruction text before contents")
    void toPromptWithSystemInstruction() {
        GeminiRequest.GeminiContent sysInstr = new GeminiRequest.GeminiContent("user",
                List.of(new GeminiRequest.GeminiContent.Part("You are a helpful assistant.")));
        GeminiRequest req = new GeminiRequest(List.of(
                new GeminiRequest.GeminiContent("user", List.of(
                        new GeminiRequest.GeminiContent.Part("hello")
                ))
        ), null, sysInstr);
        assertEquals("You are a helpful assistant.\nhello", adapter.toPrompt(req));
    }

    @Test
    @DisplayName("toPrompt handles null systemInstruction gracefully")
    void toPromptNullSystemInstruction() {
        GeminiRequest req = new GeminiRequest(List.of(
                new GeminiRequest.GeminiContent("user", List.of(
                        new GeminiRequest.GeminiContent.Part("hello")
                ))
        ), null, null);
        assertEquals("hello", adapter.toPrompt(req));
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
