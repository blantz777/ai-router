package com.lantz.airouter.config;

import com.lantz.mcpclient.ExternalMcpRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("ClusterConfig LocalConfig methods")
class ClusterConfigTest {

    @Mock private ExternalMcpRegistry externalMcpRegistry;
    private ClusterConfig config;

    @BeforeEach
    void setUp() {
        config = new ClusterConfig();
        ReflectionTestUtils.setField(config, "macProModel",  "llama3:70b");
        ReflectionTestUtils.setField(config, "mini1Model",   "mistral:7b");
        ReflectionTestUtils.setField(config, "mini2Model",   "deepseek-coder:6.7b");
        ReflectionTestUtils.setField(config, "mini3Model",   "qwen2.5-coder:32b");
        ReflectionTestUtils.setField(config, "fastModel",    "qwen2.5:7b");
        ReflectionTestUtils.setField(config, "fastUrl",      "http://localhost:11434");
        ReflectionTestUtils.setField(config, "fastTimeout",  "180s");
        ReflectionTestUtils.setField(config, "serverName",   "private-cluster");
        ReflectionTestUtils.setField(config, "externalMcpRegistry", externalMcpRegistry);
    }

    @Test
    @DisplayName("getModelsList returns 6 rows including all model names")
    void getModelsList() {
        String[][] list = config.getModelsList();
        assertAll(
                () -> assertEquals(6, list.length),
                () -> assertEquals("llama3:70b", list[0][0]),
                () -> assertEquals("qwen2.5-coder:32b", list[1][0]),
                () -> assertEquals("mistral:7b", list[2][0]),
                () -> assertEquals("deepseek-coder:6.7b", list[3][0]),
                () -> assertEquals("qwen2.5:7b", list[4][0]),
                () -> assertEquals("private-cluster", list[5][0])
        );
    }

    @Test
    @DisplayName("getDefaultModelUrl returns fastUrl")
    void getDefaultModelUrl() {
        assertEquals("http://localhost:11434", config.getDefaultModelUrl());
    }

    @Test
    @DisplayName("getDefaultModelName returns fastModel")
    void getDefaultModelName() {
        assertEquals("qwen2.5:7b", config.getDefaultModelName());
    }

    @Test
    @DisplayName("getDefaultModelTimeout returns fastTimeout")
    void getDefaultModelTimeout() {
        assertEquals("180s", config.getDefaultModelTimeout());
    }

    @Test
    @DisplayName("getSystemMessage is non-null and non-empty")
    void getSystemMessage() {
        String msg = config.getSystemMessage();
        assertNotNull(msg);
        assertFalse(msg.isBlank());
    }

    @Test
    @DisplayName("buildPromptMessage delegates to ExternalMcpRegistry")
    void buildPromptMessage() {
        when(externalMcpRegistry.buildPromptMessage(any(), any())).thenReturn("prompt text");
        String result = config.buildPromptMessage(null, null);
        assertEquals("prompt text", result);
        verify(externalMcpRegistry).buildPromptMessage(null, null);
    }
}
