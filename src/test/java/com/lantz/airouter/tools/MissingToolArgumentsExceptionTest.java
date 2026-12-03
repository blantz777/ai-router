package com.lantz.airouter.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class MissingToolArgumentsExceptionTest {

  @Test
  void exposesToolNameAndParameters() {
    List<String> missing = new ArrayList<>(List.of("a", "b"));
    MissingToolArgumentsException e = new MissingToolArgumentsException("tool_x", missing);
    missing.clear();
    assertThat(e.toolName()).isEqualTo("tool_x");
    assertThat(e.missingParameters()).containsExactly("a", "b");
    assertThat(e.getMessage()).contains("'tool_x'").endsWith("a, b");
    assertThatThrownBy(() -> e.missingParameters().add("c"))
        .isInstanceOf(UnsupportedOperationException.class);
  }
}
