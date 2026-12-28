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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.stream.Stream;
import net.blantz.airouter.feedback.RequestTrace;
import net.blantz.airouter.metrics.RouterMeters;
import net.blantz.airouter.metrics.Spans;
import net.blantz.cloudchat.ChatTurn;
import net.blantz.cloudchat.CloudChatProvider;
import net.blantz.cloudchat.CloudChatRequest;
import net.blantz.cloudchat.CloudChatResponse;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * The one way out of the LAN for chat: every cloud chat provider is wrapped by {@link #wrap}, which
 * refuses a call while cloud calls are off ({@code cluster.cloud.enabled=false}, the default) or
 * once today's spend reaches {@code cluster.cloud.daily-budget-usd}, and records every call it lets
 * through: one log line and one JSON line in {@code cluster.cloud.log-file} with the provider,
 * model, reason, tokens, cost and time — never the prompt or the answer. Today's spend is read back
 * from that file at startup, so a restart does not reset the budget. Calls to LAN and loopback
 * hosts pass straight through. It also counts what each model answered today (a free tier's
 * allowance) and keeps the {@link CloudLimits} that every gated call reports to.
 *
 * <p>The cost of a call is known only after it returns, so the last call of a day can take the
 * spend past the cap; the next one is refused. A provider that reports no token usage is charged an
 * estimate (four characters a token).
 */
@Component
@EnableConfigurationProperties(CloudProperties.class)
public class CloudGate {

  private static final Logger log = LoggerFactory.getLogger(CloudGate.class);

  /** Calls kept for {@link #status()}. */
  static final int RECENT = 20;

  private static final double PER_MILLION = 1_000_000.0;
  private static final int CHARS_PER_TOKEN = 4;
  private static final ThreadLocal<String> REASON = new ThreadLocal<>();

  private final CloudProperties props;
  private final Clock clock;
  private final ObjectMapper mapper;
  private final Path logFile;
  private final Deque<Call> recent = new ArrayDeque<>();
  private final Object lock = new Object();
  private final CloudLimits limits;
  private final Map<String, long[]> used = new TreeMap<>();
  private LocalDate day;
  private double spent;
  private int calls;

  /**
   * One cloud call.
   *
   * @param at when it returned
   * @param provider the provider's name
   * @param model the model
   * @param reason why the call was made ({@link #because})
   * @param inputTokens input tokens
   * @param outputTokens output tokens
   * @param estimated whether the tokens are an estimate (the provider reported none)
   * @param costUsd the cost in US dollars
   * @param millis how long it took
   * @param error the failure, or {@code null}
   */
  public record Call(
      Instant at,
      String provider,
      @Nullable String model,
      String reason,
      int inputTokens,
      int outputTokens,
      boolean estimated,
      double costUsd,
      long millis,
      @Nullable String error) {}

  /**
   * The gate's state, for {@code GET /api/cloud/status}.
   *
   * @param enabled whether cloud calls are on
   * @param blocked why the next cloud call would be refused, or {@code null}
   * @param dailyBudgetUsd the daily cap ({@code 0} or less: none)
   * @param spentTodayUsd spent today
   * @param callsToday cloud calls today
   * @param escalateTo where flagged local answers go
   * @param recent the latest calls, newest first
   * @param usage today's answered calls and their tokens, by provider and model
   * @param parked the models and providers a chain leaves alone for now
   */
  public record Status(
      boolean enabled,
      @Nullable String blocked,
      double dailyBudgetUsd,
      double spentTodayUsd,
      int callsToday,
      String escalateTo,
      List<Call> recent,
      List<Usage> usage,
      List<CloudLimits.Parked> parked) {}

  /**
   * What one model has answered today: what a free tier's daily allowance is counted against.
   *
   * @param provider the provider's name
   * @param model the model
   * @param requests the calls that were answered (a failed call is not counted)
   * @param tokens their input and output tokens together
   */
  public record Usage(String provider, String model, long requests, long tokens) {}

  /**
   * Creates the gate and reads today's spend back from the log.
   *
   * @param props {@code cluster.cloud.*}
   * @param mapper JSON mapper
   */
  @Autowired
  public CloudGate(final CloudProperties props, final ObjectMapper mapper) {
    this(props, mapper, Clock.system(ZoneId.systemDefault()));
  }

  CloudGate(final CloudProperties props, final ObjectMapper mapper, final Clock clock) {
    this.props = props;
    this.mapper = mapper;
    this.clock = clock;
    this.logFile = Path.of(props.getLogFile());
    this.limits = new CloudLimits(props.getCooldown(), clock);
    this.day = LocalDate.now(clock);
    load();
    log.info(
        "CloudGate: cloud calls {} — budget ${}/day, ${} spent today, log {}",
        props.isEnabled() ? "ON" : "OFF (nothing leaves the LAN)",
        props.getDailyBudgetUsd(),
        String.format("%.4f", spent),
        logFile);
  }

  /**
   * Runs a call with a reason attached, which every cloud call it makes is logged with.
   *
   * @param reason why, e.g. {@code requested}, {@code brainiac-provider}, {@code verify}
   * @param call the call
   * @param <T> its result
   * @return the call's result
   */
  public static <T> T because(final String reason, final Supplier<T> call) {
    final String outer = REASON.get();
    REASON.set(reason);
    try {
      return call.get();
    } finally {
      if (outer == null) {
        REASON.remove();
      } else {
        REASON.set(outer);
      }
    }
  }

  /**
   * Wraps a provider so its calls go through this gate.
   *
   * @param provider the provider
   * @param url the URL it calls (a LAN or loopback host is not gated)
   * @return the gated provider
   */
  public CloudChatProvider wrap(final CloudChatProvider provider, final String url) {
    return new GatedChatProvider(provider, url, this);
  }

  /**
   * Why a cloud call would be refused now.
   *
   * @return the reason, or {@code null} when cloud calls may go out
   */
  public @Nullable String blockReason() {
    if (!props.isEnabled()) return "cloud calls are off (cluster.cloud.enabled=false)";
    final double budget = props.getDailyBudgetUsd();
    final double today;
    synchronized (lock) {
      rollOver();
      today = spent;
    }
    if (budget > 0 && today >= budget) {
      return String.format(
          "today's cloud budget of $%.2f is spent ($%.4f; cluster.cloud.daily-budget-usd)",
          budget, today);
    }
    return null;
  }

  /**
   * Whether a cloud call may go out now.
   *
   * @return {@code true} when {@link #blockReason()} is {@code null}
   */
  public boolean allowed() {
    return blockReason() == null;
  }

  /**
   * Where flagged local answers are escalated.
   *
   * @return {@code cluster.cloud.escalate-to}, lower-cased
   */
  public String escalateTo() {
    final String to = props.getEscalateTo();
    return to == null ? "none" : to.strip().toLowerCase(Locale.ROOT);
  }

  /**
   * Which models are parked after a failure, and until when.
   *
   * @return the limits every gated call reports to
   */
  public CloudLimits limits() {
    return limits;
  }

  /**
   * How long the first piece of an answer from a URL may take ({@code
   * cluster.cloud.first-token-timeout}). Only a host outside the LAN has a limit: a local model may
   * be loading, or thinking for a minute, before its first piece.
   *
   * @param url the URL a provider calls
   * @return the limit, or {@code null} for none (a LAN or loopback host, or the setting at zero)
   */
  public @Nullable Duration firstTokenFor(final String url) {
    final Duration limit = props.getFirstTokenTimeout();
    return limit == null || limit.isZero() || limit.isNegative() || isLan(url) ? null : limit;
  }

  /**
   * What each model has answered today.
   *
   * @return the usage, by provider and model
   */
  public List<Usage> usage() {
    synchronized (lock) {
      rollOver();
      final List<Usage> all = new ArrayList<>();
      used.forEach(
          (key, count) -> {
            final int cut = key.indexOf('\n');
            all.add(new Usage(key.substring(0, cut), key.substring(cut + 1), count[0], count[1]));
          });
      return all;
    }
  }

  /** Refuses a call that may not go out. */
  void check(final String provider) {
    final String why = blockReason();
    if (why == null) return;
    log.info("CloudGate: refused {} reason={} — {}", provider, reason(), why);
    RouterMeters.cloudCall(provider, null, "refused", 0);
    Spans.event("cloud refused: " + provider);
    throw new CloudBlockedException(provider + " was not called: " + why);
  }

  /**
   * Runs a raw JSON call (no {@link CloudChatProvider}) through the gate: a LAN or loopback URL
   * passes straight through; otherwise the call is refused while blocked and recorded with the
   * token counts the reply reports (OpenAI {@code usage}, or Ollama's {@code prompt_eval_count} /
   * {@code eval_count}).
   *
   * @param name the call's name, for messages and the log
   * @param url the URL called
   * @param model the model
   * @param estimatedInput the input tokens to charge when the reply reports none
   * @param call the call
   * @return the call's JSON reply
   */
  public JsonNode guard(
      final String name,
      final String url,
      final @Nullable String model,
      final int estimatedInput,
      final Supplier<JsonNode> call) {
    if (isLan(url)) return call.get();
    check(name);
    final long start = System.nanoTime();
    final JsonNode reply;
    try {
      reply = call.get();
    } catch (RuntimeException e) {
      record(name, model, null, null, estimatedInput, 0, start, e.getMessage());
      throw e;
    }
    final JsonNode usage = reply.path("usage");
    record(
        name,
        model,
        firstInt(usage.path("prompt_tokens"), reply.path("prompt_eval_count")),
        firstInt(usage.path("completion_tokens"), reply.path("eval_count")),
        estimatedInput,
        0,
        start,
        null);
    return reply;
  }

  private static @Nullable Integer firstInt(final JsonNode a, final JsonNode b) {
    if (a.isNumber()) return a.asInt();
    return b.isNumber() ? b.asInt() : null;
  }

  /** Records a provider call that went out, successful or not. */
  void record(
      final String provider,
      final CloudChatRequest request,
      final @Nullable CloudChatResponse response,
      final long startNanos,
      final @Nullable String error) {
    record(
        provider,
        request.model(),
        response == null ? null : response.inputTokens(),
        response == null ? null : response.outputTokens(),
        estimate(request),
        response == null ? 0 : tokens(response.text()),
        startNanos,
        error);
  }

  /**
   * Records a call that went out: reported token counts when both are known, else the estimates.
   */
  void record(
      final String provider,
      final @Nullable String model,
      final @Nullable Integer inputTokens,
      final @Nullable Integer outputTokens,
      final int estimatedInput,
      final int estimatedOutput,
      final long startNanos,
      final @Nullable String error) {
    final long millis = (System.nanoTime() - startNanos) / 1_000_000;
    final boolean reported = inputTokens != null && outputTokens != null;
    final int in = reported ? Objects.requireNonNull(inputTokens, "reported") : estimatedInput;
    final int out = reported ? Objects.requireNonNull(outputTokens, "reported") : estimatedOutput;
    final double[] price = price(model);
    final double cost = (in * price[0] + out * price[1]) / PER_MILLION;
    final Call call =
        new Call(
            Instant.now(clock), provider, model, reason(), in, out, !reported, cost, millis, error);
    final double total;
    synchronized (lock) {
      rollOver();
      spent += cost;
      calls++;
      total = spent;
      count(call);
      recent.addFirst(call);
      while (recent.size() > RECENT) recent.removeLast();
      append(call);
    }
    RouterMeters.cloudCall(provider, model, error == null ? "ok" : "error", cost);
    Spans.tag("cloud.provider", provider);
    Spans.tag("cloud.model", model);
    Spans.tag("cloud.cost_usd", String.format(java.util.Locale.ROOT, "%.4f", cost));
    // The chat metrics' node and model for a request answered in the cloud.
    RequestTrace.node("cloud");
    RequestTrace.model(model);
    log.info(
        "CloudGate: {} model={} reason={} tokens={}/{}{} cost=${} {}ms today=${}/{}{}",
        provider,
        model,
        call.reason(),
        in,
        out,
        reported ? "" : " (estimated)",
        String.format("%.4f", cost),
        millis,
        String.format("%.4f", total),
        props.getDailyBudgetUsd() > 0 ? "$" + props.getDailyBudgetUsd() : "no cap",
        error == null ? "" : " error=" + error);
  }

  /**
   * What today's budget has left ({@code router.cloud.budget.remaining.usd}).
   *
   * @return the budget less today's spend (never below 0), or NaN when there is no cap
   */
  public double remainingUsd() {
    final double budget = props.getDailyBudgetUsd();
    if (budget <= 0) return Double.NaN;
    synchronized (lock) {
      rollOver();
      return Math.max(0, budget - spent);
    }
  }

  /**
   * The gate's state.
   *
   * @return the status
   */
  public Status status() {
    final String blocked = blockReason();
    final List<Usage> usage = usage();
    synchronized (lock) {
      rollOver();
      return new Status(
          props.isEnabled(),
          blocked,
          props.getDailyBudgetUsd(),
          spent,
          calls,
          escalateTo(),
          List.copyOf(recent),
          usage,
          limits.parked());
    }
  }

  /**
   * Whether a URL's host is on the LAN: every address it resolves to is loopback, link-local,
   * site-local (10/8, 172.16/12, 192.168/16) or an IPv6 unique local address. A host that does not
   * resolve counts as outside the LAN.
   *
   * @param url the URL
   * @return {@code true} for a LAN or loopback host
   */
  public static boolean isLan(final String url) {
    final String host;
    try {
      host = URI.create(url).getHost();
    } catch (IllegalArgumentException e) {
      return false;
    }
    if (host == null) return false;
    try {
      final InetAddress[] all = InetAddress.getAllByName(host);
      return Stream.of(all).allMatch(net.blantz.airouter.utils.UrlGuard::isLocal);
    } catch (UnknownHostException e) {
      return false;
    }
  }

  /** The price per million tokens, {input, output}, for a model. */
  double[] price(final @Nullable String model) {
    String best = null;
    for (final String key : props.getPrices().keySet()) {
      if (model != null
          && model.startsWith(key)
          && (best == null || key.length() > best.length())) {
        best = key;
      }
    }
    final String spec =
        best == null
            ? props.getDefaultPrice()
            : Objects.requireNonNull(props.getPrices().get(best), "a price key");
    try {
      final String[] parts = spec.split(",");
      return new double[] {
        Double.parseDouble(parts[0].strip()), Double.parseDouble(parts[1].strip())
      };
    } catch (RuntimeException e) {
      log.warn("CloudGate: bad price '{}' for {} — using 10,50", spec, model);
      return new double[] {10, 50};
    }
  }

  private static String reason() {
    final String current = REASON.get();
    return current == null ? "unspecified" : current;
  }

  private static int estimate(final CloudChatRequest request) {
    int total = tokens(request.system()) + tokens(request.userPrompt());
    for (final ChatTurn turn : request.history()) total += tokens(turn.text());
    return total;
  }

  /**
   * About how many tokens a text is: four characters a token.
   *
   * @param text the text (may be {@code null})
   * @return the estimate
   */
  public static int tokens(final @Nullable String text) {
    return text == null ? 0 : (text.length() + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN;
  }

  private void rollOver() {
    final LocalDate today = LocalDate.now(clock);
    if (!today.equals(day)) {
      day = today;
      spent = 0;
      calls = 0;
      used.clear();
    }
  }

  /** Adds an answered call to its model's count for the day. */
  private void count(final Call call) {
    if (call.error() != null) return;
    final long[] count =
        used.computeIfAbsent(call.provider() + '\n' + call.model(), key -> new long[2]);
    count[0]++;
    count[1] += call.inputTokens() + call.outputTokens();
  }

  private void append(final Call call) {
    try {
      final ObjectNode line =
          mapper
              .createObjectNode()
              .put("at", call.at().toString())
              .put("provider", call.provider())
              .put("model", call.model())
              .put("reason", call.reason())
              .put("inputTokens", call.inputTokens())
              .put("outputTokens", call.outputTokens())
              .put("estimated", call.estimated())
              .put("costUsd", call.costUsd())
              .put("millis", call.millis())
              .put("error", call.error());
      Files.createDirectories(logFile.toAbsolutePath().getParent());
      Files.writeString(
          logFile,
          mapper.writeValueAsString(line) + "\n",
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND);
    } catch (IOException | RuntimeException e) {
      log.warn("CloudGate: could not write {} — {}", logFile, e.toString());
    }
  }

  /** Reads today's calls back from the log: the spend, the count and the latest calls. */
  private void load() {
    if (!Files.isRegularFile(logFile)) return;
    try (Stream<String> lines = Files.lines(logFile, StandardCharsets.UTF_8)) {
      lines.forEach(this::loadLine);
    } catch (IOException | RuntimeException e) {
      log.warn("CloudGate: could not read {} — {}", logFile, e.toString());
    }
  }

  private void loadLine(final String line) {
    try {
      final JsonNode node = mapper.readTree(line);
      final Instant at = Instant.parse(node.path("at").asText());
      if (!LocalDate.ofInstant(at, clock.getZone()).equals(day)) return;
      final Call call =
          new Call(
              at,
              node.path("provider").asText(),
              node.path("model").asText(),
              node.path("reason").asText(),
              node.path("inputTokens").asInt(),
              node.path("outputTokens").asInt(),
              node.path("estimated").asBoolean(),
              node.path("costUsd").asDouble(),
              node.path("millis").asLong(),
              node.path("error").isTextual() ? node.path("error").asText() : null);
      spent += call.costUsd();
      calls++;
      count(call);
      recent.addFirst(call);
      while (recent.size() > RECENT) recent.removeLast();
    } catch (IOException | RuntimeException e) {
      log.debug("CloudGate: skipped a log line — {}", e.toString());
    }
  }
}
