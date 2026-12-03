package com.lantz.airouter.utils;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

class OutboundGuardMutationTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  @Test
  void digitOnlyRunIsNotAToken() {
    assertThat(
            OutboundGuard.check(
                "web_search",
                JSON.createObjectNode().put("query", "123456789012345678901234567890"),
                List.of()))
        .isNull();
  }

  @Test
  void placeOfExactlyMaxIsAllowed() {
    assertThat(
            OutboundGuard.check(
                "get_weather_forecast",
                JSON.createObjectNode().put("location", "y".repeat(100)),
                List.of()))
        .isNull();
  }

  @Test
  void normalStripsTrailingPunctuation() {
    assertThat(OutboundGuard.normal("https://a.example/x).")).isEqualTo("https://a.example/x");
    assertThat(OutboundGuard.normal("https://a.example/x.")).isEqualTo("https://a.example/x");
    assertThat(OutboundGuard.normal(".)")).isEmpty();
  }

  @Test
  void normalDropsFragments() {
    assertThat(OutboundGuard.normal("#top")).isEmpty();
    assertThat(OutboundGuard.normal("note#1")).isEqualTo("note");
  }

  @Test
  void schemelessUrlIsKeptAsIs() {
    assertThat(OutboundGuard.normal("//Host.example/a/")).isEqualTo("//Host.example/a/");
  }
}
