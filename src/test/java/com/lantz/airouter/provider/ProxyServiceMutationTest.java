package com.lantz.airouter.provider;

import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.lantz.airouter.TestNet.LOOPBACK;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.lantz.airouter.gate.NodeGate;
import com.lantz.airouter.gate.NodeGates;
import com.lantz.airouter.gate.Priority;
import com.lantz.airouter.registry.BackendEntry;
import com.lantz.airouter.registry.BackendType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ProxyServiceMutationTest {

  private WireMockServer wireMock;
  private BackendEntry backend;
  private final ProxyService service = new ProxyService();

  @BeforeEach
  void setUp() {
    wireMock =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    wireMock.start();
    backend =
        new BackendEntry(
            "be",
            "http://" + LOOPBACK + ":" + wireMock.port(),
            BackendType.OPENAI,
            "vision",
            "",
            "B",
            "m",
            "12");
    wireMock.stubFor(
        post(urlEqualTo("/v1/chat/completions"))
            .willReturn(okJson("{\"ok\":true}").withFixedDelay(1500)));
  }

  @AfterEach
  void tearDown() {
    wireMock.stop();
  }

  @Test
  void timeoutWithoutSecondsSuffixUsesDefault() {
    assertThat(
            service
                .forwardRawChat(new ObjectMapper().createObjectNode(), backend, "m")
                .path("ok")
                .asBoolean())
        .isTrue();
  }

  @Test
  void passthroughsWaitAtTheirPriority() throws Exception {
    wireMock.stubFor(post(urlEqualTo("/v1/chat/completions")).willReturn(okJson("{}")));
    NodeGates gates = mock(NodeGates.class);
    when(gates.acquire(anyString(), anyString(), any(Priority.class)))
        .thenReturn(mock(NodeGate.Permit.class));
    service.setNodeGates(gates);
    service.forwardRawOpenAi(new ObjectMapper().createObjectNode(), backend);
    verify(gates).acquire(anyString(), eq("m"), eq(Priority.VISION));
    service.forwardRawChat(new ObjectMapper().createObjectNode(), backend, "chat");
    verify(gates).acquire(anyString(), eq("chat"), eq(Priority.INTERACTIVE));
  }
}
