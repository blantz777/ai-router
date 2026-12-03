package com.lantz.airouter.code;

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("CodeSearchAccess (edge cases)")
class CodeSearchAccessMutationTest {

  /** Resolves every name, even none, to the caller's address. */
  private static final Function<String, InetAddress[]> ANY =
      h -> {
        try {
          return new InetAddress[] {InetAddress.getByName("10.9.9.9")};
        } catch (UnknownHostException e) {
          throw new IllegalStateException(e);
        }
      };

  @Test
  @DisplayName("no Spock host (blank or not a URL) is never resolved, so nobody else may")
  void noHostNeverResolved() {
    assertFalse(new CodeSearchAccess("", ANY).allowed("10.9.9.9"));
    assertFalse(new CodeSearchAccess(null, ANY).allowed("10.9.9.9"));
    assertFalse(new CodeSearchAccess("http://bad host:1", ANY).allowed("10.9.9.9"));
  }

  @Test
  @DisplayName("the default resolver looks the host up; another address isn't Spock's")
  void defaultResolver() {
    assertFalse(new CodeSearchAccess("http://localhost:8083").allowed("10.9.9.9"));
  }
}
