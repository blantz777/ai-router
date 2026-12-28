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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.blantz.airouter.cloud.CloudGateTest.MutableClock;
import net.blantz.airouter.config.LogCapture;
import net.blantz.cloudchat.CloudChatException;
import net.blantz.cloudchat.RateLimit;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@DisplayName("CloudChain")
class CloudChainTest {

  @TempDir Path dir;

  private final MutableClock clock = new MutableClock(Instant.parse("2026-12-27T12:00:00Z"));
  private final CloudProperties props = new CloudProperties();
  private final Model groq = new Model("groq", "Groq", "qwen");
  private final Model router = new Model("openrouter", "OpenRouter", "free-one:free");
  private final Model claude = new Model("anthropic", "Claude", "sonnet");
  private CloudGate gate;
  private CloudChain chain;

  /** A provider that answers by script and remembers what it was asked. */
  private static class Model implements CloudModel {
    private final String key;
    private final String label;
    private final String model;
    final List<String> asked = new ArrayList<>();
    boolean enabled = true;
    @Nullable RuntimeException failure;
    @Nullable String answer;

    Model(final String key, final String label, final String model) {
      this.key = key;
      this.label = label;
      this.model = model;
      this.answer = "from " + key;
    }

    @Override
    public String key() {
      return key;
    }

    @Override
    public String label() {
      return label;
    }

    @Override
    public String providerName() {
      return label + " API";
    }

    @Override
    public String model() {
      return model;
    }

    @Override
    public boolean isEnabled() {
      return enabled;
    }

    @Override
    public String generate(final String chosen, final String prompt, final String sid) {
      return reply("generate " + chosen + " " + prompt + " " + sid);
    }

    @Override
    public String instruct(
        final String chosen, final String system, final String prompt, final int maxTokens) {
      return reply("instruct " + chosen + " " + system + " " + prompt + " " + maxTokens);
    }

    private String reply(final String call) {
      asked.add(call);
      if (failure != null) throw failure;
      return answer;
    }
  }

  @BeforeEach
  void setUp() {
    props.setLogFile(dir.resolve("cloud.jsonl").toString());
    props.setEnabled(true);
    gate = new CloudGate(props, new ObjectMapper(), clock);
    chain = new CloudChain(List.of(groq, router, claude), gate, props);
  }

  /** Records an answered call of {@code tokens} tokens in all, as the gate does for a real one. */
  private void used(final Model model, final String name, final int tokens) {
    gate.record(model.providerName(), name, tokens, 0, 0, 0, System.nanoTime(), null);
  }

  @Test
  @DisplayName("the chains' settings: verify, and escalate with escalate-to behind it")
  void settings() {
    assertEquals("groq", chain.verifyChain());
    props.setVerifyChain("groq,openrouter");
    assertEquals("groq,openrouter", chain.verifyChain());

    props.setEscalateTo(" Gemini ");
    assertEquals("gemini", chain.escalateChain(), "blank: escalate-to alone");
    props.setEscalateChain("  ");
    assertEquals("gemini", chain.escalateChain());
    props.setEscalateChain(null);
    assertEquals("gemini", chain.escalateChain());
    props.setEscalateChain("anthropic,groq");
    assertEquals("anthropic,groq", chain.escalateChain());
    assertEquals(Duration.ofSeconds(20), props.getFirstTokenTimeout());
  }

  @Test
  @DisplayName("the first member answers, with its own model or the one the entry names")
  void firstAnswers() {
    final CloudChain.Answer own = chain.generate("groq,openrouter", "requested", "hi", "sid");
    final CloudChain.Answer named =
        chain.instruct(" OpenRouter : z-ai/glm:free , groq", "verify", "sys", "check", 2000);
    final CloudChain.Answer blankModel = chain.generate("groq: ", "requested", "hi", null);

    assertAll(
        () -> assertEquals(new CloudChain.Answer("from groq", "Groq"), own),
        () -> assertEquals(new CloudChain.Answer("from openrouter", "OpenRouter"), named),
        () -> assertEquals("from groq", blankModel.text()),
        () -> assertEquals(List.of("generate qwen hi sid", "generate qwen hi null"), groq.asked),
        () -> assertEquals(List.of("instruct z-ai/glm:free sys check 2000"), router.asked));
  }

  @Test
  @DisplayName("a call is logged with the chain's reason")
  void reason() {
    final List<String> reasons = new ArrayList<>();
    groq.answer = null;
    final Model spy =
        new Model("gemini", "Gemini", "flash") {
          @Override
          public String generate(final String chosen, final String prompt, final String sid) {
            gate.record("Gemini API", chosen, 1, 1, 0, 0, System.nanoTime(), null);
            reasons.add(gate.status().recent().get(0).reason());
            return "ok";
          }
        };
    final CloudChain one = new CloudChain(List.of(spy), gate, props);
    assertEquals("ok", one.generate("gemini", "verification-flagged", "q", null).text());
    assertEquals(List.of("verification-flagged"), reasons);
  }

  @Test
  @DisplayName("a member that fails or answers nothing is followed by the next")
  void movesOn() {
    groq.failure = new CloudChatException("Groq API error (HTTP 429: busy)", 429, null);
    router.answer = "  ";
    try (LogCapture log = new LogCapture(CloudChain.class)) {
      final CloudChain.Answer answer =
          chain.generate("groq,openrouter,anthropic", "verify", "hi", null);
      assertEquals(new CloudChain.Answer("from anthropic", "Claude"), answer);
      assertTrue(
          log.lines().stream()
              .anyMatch(
                  l ->
                      l.equals(
                          "CloudChain: groq:qwen failed (verify) — Groq API error (HTTP 429: busy)")),
          log.lines().toString());
      assertTrue(
          log.lines().stream()
              .anyMatch(
                  l ->
                      l.startsWith("CloudChain: anthropic:sonnet answered (verify) after: [")
                          && l.contains("groq:qwen failed: Groq API error (HTTP 429: busy)")
                          && l.contains("openrouter:free-one:free answered nothing")),
          log.lines().toString());
    }
    router.answer = null;
    assertEquals(
        "from anthropic", chain.generate("openrouter,anthropic", "verify", "hi", null).text());
  }

  @Test
  @DisplayName("an answer from the first member is not announced as a fallback")
  void quietWhenFirst() {
    try (LogCapture log = new LogCapture(CloudChain.class)) {
      chain.generate("groq,openrouter", "verify", "hi", null);
      assertTrue(log.lines().isEmpty(), log.lines().toString());
    }
  }

  @Test
  @DisplayName("no member answers: the error says what became of each")
  void exhausted() {
    groq.enabled = false;
    router.failure = new IllegalStateException("boom");
    final CloudChainException e =
        assertThrows(
            CloudChainException.class,
            () ->
                chain.generate("groq, mistral:big, openrouter,none,local,,", "verify", "hi", null));
    assertEquals(
        "No cloud provider answered (verify): groq has no key; mistral:big is not a cloud"
            + " provider the router knows; openrouter:free-one:free failed: boom",
        e.getMessage());
    assertTrue(groq.asked.isEmpty(), "a member without a key is not called");

    for (final String empty : new String[] {null, "", " , ", "none", "LOCAL"}) {
      assertEquals(
          "No cloud provider answered (x): ",
          assertThrows(CloudChainException.class, () -> chain.generate(empty, "x", "hi", null))
              .getMessage());
      assertFalse(chain.available(empty));
      assertTrue(chain.state(empty).isEmpty());
    }
  }

  @Test
  @DisplayName("the gate shut: the refusal passes through, no later member is tried")
  void blocked() {
    props.setEnabled(false);
    groq.failure = new CloudBlockedException("Groq API was not called: cloud calls are off");
    assertThrows(
        CloudBlockedException.class, () -> chain.generate("groq,openrouter", "verify", "hi", null));
    assertTrue(router.asked.isEmpty());
    assertFalse(chain.available("groq,openrouter"), "nothing is available with the gate shut");
    assertTrue(chain.state("groq").get(0).ready(), "the member itself is fine");
  }

  @Test
  @DisplayName("a parked member is passed over, by its model or with its whole provider")
  void parked() {
    gate.limits()
        .failed(
            "Groq API",
            "qwen",
            new CloudChatException(
                "busy", 429, new RateLimit(Duration.ofSeconds(90), Map.of()), null));
    gate.limits().failed("OpenRouter API", "anything", new CloudChatException("pay", 402, null));

    assertEquals(
        "from anthropic", chain.generate("groq,openrouter,anthropic", "v", "hi", null).text());
    assertTrue(groq.asked.isEmpty());
    assertTrue(router.asked.isEmpty());

    final List<CloudChain.MemberState> state =
        chain.state("groq,groq:other,openrouter:x:free,anthropic");
    final String at =
        java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss")
            .format(clock.instant().plusSeconds(90).atZone(java.time.ZoneId.systemDefault()));
    assertAll(
        () -> assertEquals("groq:qwen", state.get(0).member()),
        () -> assertFalse(state.get(0).ready()),
        () -> assertEquals("is parked until " + at + " (busy)", state.get(0).why()),
        () -> assertTrue(state.get(1).ready(), "another model of the same provider"),
        () -> assertNull(state.get(1).why()),
        () -> assertFalse(state.get(2).ready(), "the whole provider is parked"),
        () -> assertTrue(state.get(2).why().endsWith("(HTTP 402: no credit)"), state.get(2).why()),
        () ->
            assertEquals(new CloudChain.MemberState("anthropic:sonnet", true, null), state.get(3)));
    assertTrue(chain.available("groq,anthropic"));
    assertFalse(chain.available("groq,openrouter"));

    clock.advance(Duration.ofSeconds(90));
    assertEquals("from groq", chain.generate("groq,anthropic", "v", "hi", null).text());
  }

  @Test
  @DisplayName("state names an entry that is no provider, and one without a key")
  void stateOfOthers() {
    claude.enabled = false;
    assertEquals(
        List.of(
            new CloudChain.MemberState(
                "mistral:big", false, "is not a cloud provider the router knows"),
            new CloudChain.MemberState("anthropic:sonnet", false, "has no key")),
        chain.state("mistral:big,anthropic"));
  }

  @Test
  @DisplayName("a free allowance: requests or tokens used up pass the member over")
  void quota() {
    props.getLimits().put("groq:*", "2,0");
    props.getLimits().put("anthropic:*", "0,1000");
    used(groq, "qwen", 10);
    assertTrue(chain.state("groq").get(0).ready(), "one of two");
    used(groq, "qwen", 10);
    assertEquals("has used today's free requests (2 of 2)", chain.state("groq").get(0).why());

    used(claude, "sonnet", 999);
    assertTrue(chain.state("anthropic").get(0).ready(), "999 of 1000 tokens");
    used(claude, "sonnet", 1);
    assertEquals(
        "has used today's free tokens (1000 of 1000)", chain.state("anthropic").get(0).why());

    assertEquals(
        "from openrouter", chain.generate("groq,anthropic,openrouter", "v", "hi", null).text());
    assertTrue(groq.asked.isEmpty());

    clock.advance(Duration.ofHours(12));
    assertTrue(chain.state("groq").get(0).ready(), "a new day");
  }

  @Test
  @DisplayName("the models that fit one key share its allowance; the longest key that fits wins")
  void sharedQuota() {
    props.getLimits().put("openrouter:*:free", "3,0");
    props.getLimits().put("openrouter:*", "100,0");
    props.getLimits().put("openrouter:paid/special", "1,0");
    props.getLimits().put("groq:qw", "1,0");
    used(router, "a:free", 1);
    used(router, "b:free", 1);
    used(router, "paid/model", 1);
    used(groq, "c:free", 1);
    used(groq, "qwen", 1);
    assertTrue(chain.state("openrouter:a:free").get(0).ready(), "two free calls of three");
    used(router, "c:free", 1);

    assertAll(
        () ->
            assertEquals(
                "has used today's free requests (3 of 3)",
                chain.state("openrouter:a:free").get(0).why()),
        () ->
            assertEquals(
                "has used today's free requests (3 of 3)",
                chain.state("openrouter:never-used:free").get(0).why()),
        () -> assertTrue(chain.state("openrouter:paid/model").get(0).ready(), "4 of 100"),
        () -> assertTrue(chain.state("openrouter:paid/special").get(0).ready(), "0 of 1"),
        () -> assertTrue(chain.state("groq").get(0).ready(), "'groq:qw' is not 'groq:qwen'"));
  }

  @Test
  @DisplayName("a limit that is not two numbers counts nothing, and says so")
  void badLimit() {
    props.getLimits().put("groq:*", "lots");
    props.getLimits().put("anthropic:*", "5");
    used(groq, "qwen", 10);
    try (LogCapture log = new LogCapture(CloudChain.class)) {
      assertTrue(chain.state("groq").get(0).ready());
      assertTrue(chain.state("anthropic").get(0).ready());
      assertEquals(
          List.of(
              "CloudChain: bad cluster.cloud.limits[groq:*]='lots' — not counted",
              "CloudChain: bad cluster.cloud.limits[anthropic:*]='5' — not counted"),
          log.lines());
    }
  }

  @Test
  @DisplayName("a failed call is not counted against the allowance")
  void failuresNotCounted() {
    props.getLimits().put("groq:*", "1,0");
    gate.record("Groq API", "qwen", null, null, 5, 0, System.nanoTime(), "HTTP 500");
    assertTrue(chain.state("groq").get(0).ready());
  }

  @Test
  @DisplayName("the status controller lists both chains")
  void controller() {
    props.setVerifyChain("groq");
    props.setEscalateChain("anthropic,nobody");
    final Map<String, List<CloudChain.MemberState>> chains =
        new CloudStatusController(gate, chain).chains();
    assertEquals(List.of("verify", "escalate"), List.copyOf(chains.keySet()));
    assertEquals(
        List.of(new CloudChain.MemberState("groq:qwen", true, null)), chains.get("verify"));
    assertEquals(2, chains.get("escalate").size());
    assertFalse(chains.get("escalate").get(1).ready());
  }
}
