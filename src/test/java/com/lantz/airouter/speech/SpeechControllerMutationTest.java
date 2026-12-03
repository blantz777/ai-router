package com.lantz.airouter.speech;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.lantz.airouter.TestNet.LOOPBACK;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/** The TTS counters, the input limit's edge and the logged time. */
@DisplayName("SpeechController: counters, limit and timing")
class SpeechControllerMutationTest {

  private final ObjectMapper mapper = new ObjectMapper();
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final Logger logger = (Logger) LoggerFactory.getLogger(SpeechController.class);
  private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
  private Level level;
  private WireMockServer wireMock;
  private SpeechController controller;

  @BeforeEach
  void setUp() {
    Metrics.globalRegistry.clear();
    Metrics.addRegistry(registry);
    level = logger.getLevel();
    logger.setLevel(Level.INFO);
    logs.start();
    logger.addAppender(logs);
    wireMock =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    wireMock.start();
    final SpeechProperties props = new SpeechProperties();
    props.setUrl("http://" + LOOPBACK + ":" + wireMock.port());
    props.setMaxInputChars(10);
    props.setTimeout(Duration.ofSeconds(5));
    final SpeechProperties.Voice spock = new SpeechProperties.Voice();
    spock.setRefAudio("/voices/spock.wav");
    spock.setRefText("Fascinating.");
    props.setVoices(new java.util.LinkedHashMap<>(Map.of("spock", spock)));
    controller = new SpeechController(props);
  }

  @AfterEach
  void tearDown() {
    wireMock.stop();
    logger.detachAppender(logs);
    logger.setLevel(level);
    Metrics.removeRegistry(registry);
  }

  private double count(final String result) {
    final Counter c = registry.find("airouter.tts").tag("result", result).counter();
    return c == null ? 0 : c.count();
  }

  @Test
  @DisplayName("input exactly at the limit is spoken; counted ok with its time in ms")
  void atTheLimit() throws Exception {
    wireMock.stubFor(
        post("/v1/audio/speech").willReturn(aResponse().withStatus(200).withBody(new byte[3])));

    assertThat(
            controller
                .speech(mapper.readTree("{\"input\":\"0123456789\"}"))
                .getStatusCode()
                .value())
        .isEqualTo(200);

    assertThat(count("ok")).isEqualTo(1);
    final ILoggingEvent spoken =
        logs.list.stream()
            .filter(e -> e.getMessage().startsWith("TTS: {} chars"))
            .findFirst()
            .orElseThrow();
    assertThat(spoken.getArgumentArray()[0]).isEqualTo(10);
    assertThat((Long) spoken.getArgumentArray()[2]).isBetween(0L, 10_000L);
    assertThat(spoken.getArgumentArray()[3]).isEqualTo(3);
  }

  @Test
  @DisplayName("a failing server is counted by its status")
  void failureCounted() throws Exception {
    wireMock.stubFor(post("/v1/audio/speech").willReturn(aResponse().withStatus(502)));

    assertThat(controller.speech(mapper.readTree("{\"input\":\"Hi\"}")).getStatusCode().value())
        .isEqualTo(503);

    assertThat(count("http_502")).isEqualTo(1);
    assertThat(count("ok")).isZero();
  }
}
