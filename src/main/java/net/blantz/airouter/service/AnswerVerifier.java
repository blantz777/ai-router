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
package net.blantz.airouter.service;

import java.util.function.Function;
import net.blantz.airouter.agents.Critic1Agent;
import net.blantz.airouter.cloud.CloudGate;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The verification pass on local StrongAgent answers ({@code cluster.routing.verify-strong}): a
 * check that flags uncertain claims, by Groq when it is enabled and otherwise by Critic 1 on a
 * one-shot memory id, plus a rewrite of a flagged answer (or, for a streamed answer that has
 * already been shown, just the flagged claims to append as a note).
 */
@Component
public class AnswerVerifier {

  private static final Logger log = LoggerFactory.getLogger(AnswerVerifier.class);

  private final GroqService groqVerifier;
  private final Critic1Agent critic1Agent;
  private final ConversationMemoryService memory;
  private final boolean verifyStrong;

  /**
   * Creates the verifier.
   *
   * @param groqVerifier Groq, used for the check and rewrite when enabled (may be {@code null})
   * @param critic1Agent the fallback verifier
   * @param memory one-shot memory ids for Critic 1's calls
   * @param verifyStrong {@code cluster.routing.verify-strong} (default {@code true})
   */
  public AnswerVerifier(
      final GroqService groqVerifier,
      final Critic1Agent critic1Agent,
      final ConversationMemoryService memory,
      @Value("${cluster.routing.verify-strong:true}") final boolean verifyStrong) {
    this.groqVerifier = groqVerifier;
    this.critic1Agent = critic1Agent;
    this.memory = memory;
    this.verifyStrong = verifyStrong;
  }

  /**
   * Whether verification is on.
   *
   * @return {@code cluster.routing.verify-strong}
   */
  public boolean isEnabled() {
    return verifyStrong;
  }

  /**
   * Runs only the verifier's check (no rewrite) on a streamed StrongAgent answer.
   *
   * @param sid the session id
   * @param prompt the question
   * @param response the answer
   * @return the flagged claims, or {@code null} when it verified, verification is off, or the check
   *     failed
   */
  public @Nullable String flags(final String sid, final String prompt, final String response) {
    if (!verifyStrong) return null;
    final boolean useGroq = useGroq();
    log.info("Verification: starting {} pass session={}", useGroq ? "Groq" : "critic1", sid);
    try {
      final String verdict = verdict(sid, prompt, response, useGroq);
      if (isVerified(verdict)) {
        log.info("Verification: VERIFIED session={}", sid);
        return null;
      }
      log.info("Verification: flagged claims session={} — appended as a note", sid);
      return verdict.strip();
    } catch (Exception e) {
      log.warn("Verification: verify pass failed session={} — no note", sid, e);
      return null;
    }
  }

  /**
   * Runs the verification pass on a StrongAgent response when enabled. If the verifier finds no
   * issues it returns "VERIFIED" and the original response is returned unchanged; otherwise the
   * correction pass rewrites it. Any failure, or an empty rewrite, keeps the original.
   *
   * @param sid the session id
   * @param prompt the question
   * @param response the answer
   * @return the verified, corrected or original response
   */
  public String apply(final String sid, final String prompt, final String response) {
    return apply(sid, prompt, response, null);
  }

  /**
   * Runs the verification pass as {@link #apply(String, String, String)} does, but when the check
   * flags claims it first asks {@code escalate} for a better answer (a cloud model, given the
   * flagged claims); that answer replaces the local one. When there is no escalation, or it fails
   * or answers blank, the correction pass runs as usual.
   *
   * @param sid the session id
   * @param prompt the question
   * @param response the answer
   * @param escalate gives a replacement answer for the flagged claims, or {@code null} for none
   * @return the escalated, verified, corrected or original response
   */
  public String apply(
      final String sid,
      final String prompt,
      final String response,
      final @Nullable Function<String, String> escalate) {
    if (!verifyStrong) {
      return response;
    }
    final boolean useGroq = useGroq();
    log.info("Verification: starting {} pass session={}", useGroq ? "Groq" : "critic1", sid);
    try {
      final String verdict = verdict(sid, prompt, response, useGroq);
      if (isVerified(verdict)) {
        log.info("Verification: VERIFIED session={}", sid);
        return response;
      }
      final String escalated = escalate(sid, verdict.strip(), escalate);
      if (escalated != null) return escalated;
      log.info(
          "Verification: flagged claims session={} — correcting via {}",
          sid,
          useGroq ? "Groq" : "critic1");
      return correct(sid, prompt, response, verdict.strip(), useGroq);
    } catch (Exception e) {
      log.warn("Verification: verify pass failed session={} — returning original", sid, e);
      return response;
    }
  }

  private static @Nullable String escalate(
      final String sid, final String flagged, final @Nullable Function<String, String> escalate) {
    if (escalate == null) return null;
    try {
      final String answer = escalate.apply(flagged);
      if (answer != null && !answer.isBlank()) {
        log.info("Verification: flagged claims session={} — escalated answer used", sid);
        return answer;
      }
      log.warn("Verification: escalation answered blank session={} — correcting", sid);
    } catch (Exception e) {
      log.warn("Verification: escalation failed session={} — correcting: {}", sid, e.toString());
    }
    return null;
  }

  private String correct(
      final String sid,
      final String prompt,
      final String response,
      final String flagged,
      final boolean useGroq) {
    final String correctionPrompt =
        "Original question:\n"
            + prompt
            + "\n\nOriginal response:\n"
            + response
            + "\n\nFlagged claims to fix or qualify:\n"
            + flagged;
    try {
      final String corrected =
          useGroq
              ? CloudGate.because("verify", () -> groqVerifier.correct(correctionPrompt))
              : memory.oneShot(sid, "correct", id -> critic1Agent.correct(id, correctionPrompt));
      if (corrected == null || corrected.isBlank()) {
        log.warn("Verification: correction returned empty — using original session={}", sid);
        return response;
      }
      log.info("Verification: correction applied session={}", sid);
      return corrected;
    } catch (Exception ce) {
      log.warn("Verification: correction failed session={} — using original", sid, ce);
      return response;
    }
  }

  private boolean useGroq() {
    return groqVerifier != null && groqVerifier.isEnabled() && !groqVerifier.isBlocked();
  }

  private String verdict(
      final String sid, final String prompt, final String response, final boolean useGroq) {
    final String verifyPrompt =
        "Question asked:\n" + prompt + "\n\nResponse to verify:\n" + response;
    return useGroq
        ? CloudGate.because("verify", () -> groqVerifier.verify(verifyPrompt))
        : memory.oneShot(sid, "verify", id -> critic1Agent.verify(id, verifyPrompt));
  }

  private static boolean isVerified(final String verdict) {
    return verdict == null || verdict.isBlank() || "VERIFIED".equalsIgnoreCase(verdict.strip());
  }
}
