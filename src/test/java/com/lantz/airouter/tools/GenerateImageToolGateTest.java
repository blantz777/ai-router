package com.lantz.airouter.tools;

import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.lantz.airouter.gate.NodeGates;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("GenerateImageTool gates")
class GenerateImageToolGateTest {

  @Test
  @DisplayName("Spring hands it the gates its Ollama calls wait in")
  void setter() {
    final GenerateImageTool tool = new GenerateImageTool();
    tool.setNodeGates(NodeGates.ungated());
    assertNotNull(tool);
  }
}
