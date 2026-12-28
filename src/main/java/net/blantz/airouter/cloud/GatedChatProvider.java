/*
 * Copyright (C) 2026 Brian Lantz
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later
 * version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY
 * WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
 * PARTICULAR PURPOSE. See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with
 * this program. If not, see <https://www.gnu.org/licenses/>.
 */
package net.blantz.airouter.cloud;

import net.blantz.cloudchat.CloudChatException;
import net.blantz.cloudchat.CloudChatProvider;
import net.blantz.cloudchat.CloudChatRequest;
import net.blantz.cloudchat.CloudChatResponse;

/**
 * A {@link CloudChatProvider} that asks the {@link CloudGate} first and records each call there,
 * and tells {@link CloudLimits} how it went. A provider on the LAN passes straight through.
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
      gate.limits().succeeded(inner.name(), request.model(), response.rateLimit());
      return response;
    } catch (CloudChatException e) {
      gate.record(inner.name(), request, null, start, e.getMessage());
      gate.limits().failed(inner.name(), request.model(), e);
      throw e;
    }
  }
}
