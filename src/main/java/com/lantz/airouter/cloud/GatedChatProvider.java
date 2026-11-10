package com.lantz.airouter.cloud;

import com.lantz.cloudchat.CloudChatException;
import com.lantz.cloudchat.CloudChatProvider;
import com.lantz.cloudchat.CloudChatRequest;
import com.lantz.cloudchat.CloudChatResponse;

/**
 * A {@link CloudChatProvider} that asks the {@link CloudGate} first and records each call there. A
 * provider on the LAN passes straight through.
 */
final class GatedChatProvider implements CloudChatProvider {

  private final CloudChatProvider inner;
  private final boolean lan;
  private final CloudGate gate;

  GatedChatProvider(final CloudChatProvider inner, final String url, final CloudGate gate) {
    this.inner = inner;
    this.lan = CloudGate.isLan(url);
    this.gate = gate;
  }

  @Override
  public String name() {
    return inner.name();
  }

  @Override
  public CloudChatResponse send(final CloudChatRequest request) {
    if (lan) return inner.send(request);
    gate.check(inner.name());
    final long start = System.nanoTime();
    try {
      final CloudChatResponse response = inner.send(request);
      gate.record(inner.name(), request, response, start, null);
      return response;
    } catch (CloudChatException e) {
      gate.record(inner.name(), request, null, start, e.getMessage());
      throw e;
    }
  }
}
