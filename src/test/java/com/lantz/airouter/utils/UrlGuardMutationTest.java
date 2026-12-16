package com.lantz.airouter.utils;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import org.junit.jupiter.api.Test;

class UrlGuardMutationTest {

  @Test
  void ipv4WithUniqueLocalLikeFirstByteIsNotLocal() throws Exception {
    assertThat(UrlGuard.isLocal(InetAddress.getByName("252.1.2.3"))).isFalse();
    assertThat(UrlGuard.isLocal(InetAddress.getByName("fd00::1"))).isTrue();
  }
}
