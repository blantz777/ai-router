package com.lantz.airouter.utils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.util.List;
import org.junit.jupiter.api.Test;

class UrlGuardMutationTest {

  @Test
  void ipv4WithUniqueLocalLikeFirstByteIsNotLocal() throws Exception {
    assertThat(UrlGuard.isLocal(InetAddress.getByName("252.1.2.3"))).isFalse();
    assertThat(UrlGuard.isLocal(InetAddress.getByName("fd00::1"))).isTrue();
  }

  @Test
  void blankPrefixAllowsNothing() {
    assertThatThrownBy(() -> UrlGuard.check("http://10.0.0.1/x", List.of("", " ")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("addresses on this network");
  }

  @Test
  void otherPrefixDoesNotAllow() {
    assertThatThrownBy(() -> UrlGuard.check("http://10.0.0.1/x", List.of("http://10.0.0.2/")))
        .isInstanceOf(IllegalArgumentException.class);
    UrlGuard.check("http://10.0.0.1/x", List.of("http://10.0.0.1/"));
  }
}
