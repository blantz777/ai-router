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

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Asks the cloud providers of a chain in turn until one answers (Ai-router#54). A chain is a
 * comma-separated setting of {@code <provider>} or {@code <provider>:<model>} entries ({@code
 * groq,openrouter:nvidia/nemotron-3.5-super-vl:free}). A member is skipped without a call when it
 * has no key, is parked after a failure ({@link CloudLimits}) or has used its free allowance for
 * the day ({@code cluster.cloud.limits}); a member that fails or answers nothing is followed by the
 * next. The {@link CloudGate} still decides whether anything leaves the LAN: with it shut, no chain
 * has a member.
 */
@Component
public class CloudChain {

  private static final Logger log = LoggerFactory.getLogger(CloudChain.class);

  private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");

  /**
   * A chain's answer.
   *
   * @param text the answer
   * @param label the provider that gave it, for people
   */
  public record Answer(String text, String label) {}

  /**
   * A chain member and whether it would be asked now.
   *
   * @param member the entry as the chain names it, with the model it means
   * @param ready whether it would be asked
   * @param why why not, or {@code null} when ready
   */
  public record MemberState(String member, boolean ready, @Nullable String why) {}

  private record Member(CloudModel service, String model) {
    String spec() {
      return service.key() + ':' + model;
    }
  }

  private final Map<String, CloudModel> models = new LinkedHashMap<>();
  private final CloudGate gate;
  private final CloudProperties props;

  /**
   * Creates the chain runner.
   *
   * @param models every cloud provider the router knows
   * @param gate the cloud gate
   * @param props {@code cluster.cloud.*}
   */
  public CloudChain(
      final List<CloudModel> models, final CloudGate gate, final CloudProperties props) {
    models.forEach(model -> this.models.put(model.key(), model));
    this.gate = gate;
    this.props = props;
  }

  /**
   * The chain that checks local answers.
   *
   * @return {@code cluster.cloud.verify-chain}
   */
  public String verifyChain() {
    return props.getVerifyChain();
  }

  /**
   * The chain a flagged local answer is sent to.
   *
   * @return {@code cluster.cloud.escalate-chain}, or {@code cluster.cloud.escalate-to} when that is
   *     blank
   */
  public String escalateChain() {
    final String chain = props.getEscalateChain();
    return chain == null || chain.isBlank() ? gate.escalateTo() : chain;
  }

  /**
   * Whether a chain could answer now: cloud calls may go out and a member is ready.
   *
   * @param chain a chain setting
   * @return {@code true} when a call to it would reach a provider
   */
  public boolean available(final @Nullable String chain) {
    return gate.allowed() && state(chain).stream().anyMatch(MemberState::ready);
  }

  /**
   * Each member of a chain and whether it would be asked now.
   *
   * @param chain a chain setting
   * @return the members, in order
   */
  public List<MemberState> state(final @Nullable String chain) {
    final List<MemberState> all = new ArrayList<>();
    for (final String entry : entries(chain)) {
      final Member member = member(entry);
      if (member == null) {
        all.add(new MemberState(entry, false, "is not a cloud provider the router knows"));
      } else {
        final String why = notReady(member);
        all.add(new MemberState(member.spec(), why == null, why));
      }
    }
    return all;
  }

  /**
   * Answers a prompt with the first member that can ({@link CloudModel#generate}).
   *
   * @param chain a chain setting
   * @param reason why the call is made, for the gate's log
   * @param prompt the user's message
   * @param sid the session whose history goes with it, or {@code null}
   * @return the answer and who gave it
   * @throws CloudChainException when no member answered
   * @throws CloudBlockedException when the gate refuses cloud calls
   */
  public Answer generate(
      final @Nullable String chain,
      final String reason,
      final String prompt,
      final @Nullable String sid) {
    return run(chain, reason, m -> m.service().generate(m.model(), prompt, sid));
  }

  /**
   * Runs one instruction with the first member that can ({@link CloudModel#instruct}).
   *
   * @param chain a chain setting
   * @param reason why the call is made, for the gate's log
   * @param system the system prompt
   * @param prompt the user prompt
   * @param maxTokens the most tokens the reply may take
   * @return the reply and who gave it
   * @throws CloudChainException when no member answered
   * @throws CloudBlockedException when the gate refuses cloud calls
   */
  public Answer instruct(
      final @Nullable String chain,
      final String reason,
      final String system,
      final String prompt,
      final int maxTokens) {
    return run(chain, reason, m -> m.service().instruct(m.model(), system, prompt, maxTokens));
  }

  private Answer run(
      final @Nullable String chain, final String reason, final Function<Member, String> call) {
    final List<String> passed = new ArrayList<>();
    for (final String entry : entries(chain)) {
      final Member member = member(entry);
      final String why =
          member == null ? "is not a cloud provider the router knows" : notReady(member);
      if (member == null || why != null) {
        passed.add(entry + " " + why);
        continue;
      }
      try {
        final String text = CloudGate.because(reason, () -> call.apply(member));
        if (text != null && !text.isBlank()) {
          if (!passed.isEmpty()) {
            log.info("CloudChain: {} answered ({}) after: {}", member.spec(), reason, passed);
          }
          return new Answer(text, member.service().label());
        }
        passed.add(member.spec() + " answered nothing");
      } catch (CloudBlockedException e) {
        throw e;
      } catch (RuntimeException e) {
        log.warn("CloudChain: {} failed ({}) — {}", member.spec(), reason, e.getMessage());
        passed.add(member.spec() + " failed: " + e.getMessage());
      }
    }
    throw new CloudChainException(
        "No cloud provider answered (" + reason + "): " + String.join("; ", passed));
  }

  /** Why a member would not be asked now, or {@code null} when it would. */
  private @Nullable String notReady(final Member member) {
    final CloudModel service = member.service();
    if (!service.isEnabled()) return "has no key";
    final CloudLimits.Parked parked = gate.limits().parked(service.providerName(), member.model());
    if (parked != null) {
      return "is parked until "
          + TIME.format(parked.until().atZone(ZoneId.systemDefault()))
          + " ("
          + parked.why()
          + ")";
    }
    return quotaUsed(member);
  }

  /** Says so when the member's free allowance for the day is used, else {@code null}. */
  private @Nullable String quotaUsed(final Member member) {
    String best = null;
    for (final String key : props.getLimits().keySet()) {
      if (glob(key).matcher(member.spec()).matches()
          && (best == null || key.length() > best.length())) {
        best = key;
      }
    }
    if (best == null) return null;
    final long[] limit = limit(best);
    final Pattern shared = glob(best);
    final String provider = member.service().providerName();
    long requests = 0;
    long tokens = 0;
    for (final CloudGate.Usage usage : gate.usage()) {
      if (usage.provider().equals(provider)
          && shared.matcher(member.service().key() + ':' + usage.model()).matches()) {
        requests += usage.requests();
        tokens += usage.tokens();
      }
    }
    if (limit[0] > 0 && requests >= limit[0]) {
      return "has used today's free requests (" + requests + " of " + limit[0] + ")";
    }
    if (limit[1] > 0 && tokens >= limit[1]) {
      return "has used today's free tokens (" + tokens + " of " + limit[1] + ")";
    }
    return null;
  }

  /** {@code "requests,tokens"} as numbers; a bad setting counts nothing. */
  private long[] limit(final String key) {
    final String spec = String.valueOf(props.getLimits().get(key));
    try {
      final String[] parts = spec.split(",");
      return new long[] {Long.parseLong(parts[0].strip()), Long.parseLong(parts[1].strip())};
    } catch (RuntimeException e) {
      log.warn("CloudChain: bad cluster.cloud.limits[{}]='{}' — not counted", key, spec);
      return new long[] {0, 0};
    }
  }

  private static Pattern glob(final String key) {
    final StringBuilder regex = new StringBuilder();
    for (final String part : key.split("\\*", -1)) {
      if (regex.length() > 0) regex.append(".*");
      regex.append(Pattern.quote(part));
    }
    return Pattern.compile(regex.toString());
  }

  private @Nullable Member member(final String entry) {
    final CloudModel service = models.get(key(entry));
    if (service == null) return null;
    final int colon = entry.indexOf(':');
    final String model = colon < 0 ? "" : entry.substring(colon + 1).strip();
    return new Member(service, model.isEmpty() ? service.model() : model);
  }

  private static String key(final String entry) {
    final int colon = entry.indexOf(':');
    return (colon < 0 ? entry : entry.substring(0, colon)).strip().toLowerCase(Locale.ROOT);
  }

  /** A chain setting's entries; {@code none} and {@code local} name no cloud provider. */
  private static List<String> entries(final @Nullable String chain) {
    final List<String> entries = new ArrayList<>();
    for (final String entry : (chain == null ? "" : chain).split(",")) {
      final String one = entry.strip();
      if (!one.isEmpty() && !"none".equalsIgnoreCase(one) && !"local".equalsIgnoreCase(one)) {
        entries.add(one);
      }
    }
    return entries;
  }
}
