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
package net.blantz.airouter.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class ClientTagTest {

  @Test
  @DisplayName("User-Agents map to coarse client names")
  void classify() {
    assertThat(ClientTag.classify(null)).isEqualTo("none");
    assertThat(ClientTag.classify(" ")).isEqualTo("none");
    assertThat(ClientTag.classify("claude-cli/2.1.30 (external, cli)")).isEqualTo("claude-code");
    assertThat(ClientTag.classify("Claude-Code/3")).isEqualTo("claude-code");
    assertThat(ClientTag.classify("GeminiCLI/0.9.0 (darwin; arm64)")).isEqualTo("gemini-cli");
    assertThat(ClientTag.classify("gemini-cli/1")).isEqualTo("gemini-cli");
    assertThat(ClientTag.classify("Java-http-client/27")).isEqualTo("java");
    assertThat(ClientTag.classify("ollama/0.32.6 (arm64 darwin)")).isEqualTo("ollama");
    assertThat(ClientTag.classify("python-httpx/0.28")).isEqualTo("python");
    assertThat(ClientTag.classify("curl/8.7.1")).isEqualTo("curl");
    assertThat(ClientTag.classify("Mozilla/5.0 (Macintosh)")).isEqualTo("browser");
    assertThat(ClientTag.classify("Reins/1.0")).isEqualTo("other");
  }

  @Test
  @DisplayName("the filter holds the client while the request runs, then restores what was there")
  void filter() throws Exception {
    final MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/messages");
    request.addHeader("User-Agent", "claude-cli/2.1.30");
    final AtomicReference<String> during = new AtomicReference<>();
    final AtomicReference<String> onChild = new AtomicReference<>();
    final MockFilterChain chain =
        new MockFilterChain() {
          @Override
          public void doFilter(
              final jakarta.servlet.ServletRequest req, final jakarta.servlet.ServletResponse res) {
            during.set(ClientTag.current());
            // A stream's virtual thread inherits it.
            final Thread t = Thread.ofVirtual().start(() -> onChild.set(ClientTag.current()));
            try {
              t.join();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
        };
    ClientTag.runAs(
        "outer",
        () -> {
          try {
            new ClientTag.Filter().doFilter(request, new MockHttpServletResponse(), chain);
          } catch (Exception e) {
            throw new IllegalStateException(e);
          }
          assertThat(ClientTag.current()).isEqualTo("outer");
        });
    assertThat(during.get()).isEqualTo("claude-code");
    assertThat(onChild.get()).isEqualTo("claude-code");
    assertThat(ClientTag.current()).isEqualTo("none");
  }

  @Test
  @DisplayName("the decorator runs a task as the submitter's client, whatever its thread had")
  void decorator() {
    final AtomicReference<String> seen = new AtomicReference<>();
    final Runnable record = () -> seen.set(ClientTag.current());
    // Submitted by a request with no client: runs as none, even on a thread that had one.
    final Runnable noClient = ClientTag.decorator().decorate(record);
    ClientTag.runAs("stale", noClient);
    assertThat(seen.get()).isEqualTo("none");
    // Submitted by a Java client's request.
    final Runnable[] decorated = new Runnable[1];
    ClientTag.runAs("java", () -> decorated[0] = ClientTag.decorator().decorate(record));
    ClientTag.runAs(
        "stale",
        () -> {
          decorated[0].run();
          assertThat(ClientTag.current()).isEqualTo("stale");
        });
    assertThat(seen.get()).isEqualTo("java");
  }
}
