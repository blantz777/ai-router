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

import org.jspecify.annotations.Nullable;

/** Routing roles that the cluster can dispatch to. */
public enum Role {
  /** Routes to {@link net.blantz.airouter.agents.PlannerAgent}. */
  PLAN("plan"),
  /** Routes to {@link net.blantz.airouter.agents.CoderAgent}. */
  CODE("code"),
  /**
   * Routes to parallel {@link net.blantz.airouter.agents.Critic1Agent} and {@link
   * net.blantz.airouter.agents.Critic2Agent}.
   */
  REVIEW("review"),
  /** Routes to {@link net.blantz.airouter.agents.RagAgent}. */
  RAG("rag"),
  /** Routes to {@link net.blantz.airouter.agents.StrongAgent}. */
  STRONG("brainiac"),
  /** Falls through to {@link net.blantz.airouter.agents.FastAgent}. */
  FAST("fast"),
  /**
   * Vision/OCR requests. Never routed through a text-only agent — handled as a raw multimodal
   * passthrough to the vision backend; see {@link VisionRouteHandler#passthrough}.
   */
  VISION("vision"),
  /**
   * Apple's on-device Foundation Model ({@code fm serve}) for short jobs: titles, summaries, tags,
   * OCR. A raw passthrough that picks the backend by prompt size; see {@link AppleRouteHandler}.
   */
  APPLE("apple"),
  /**
   * Directly selects the Groq cloud provider (Llama), bypassing {@code cluster.brainiac.provider}.
   * See {@link GroqService}.
   */
  GROQ("groq"),
  /**
   * Directly selects the Gemini cloud provider, bypassing {@code cluster.brainiac.provider}. See
   * {@link GeminiCloudService}.
   */
  GEMINI("gemini"),
  /**
   * Directly selects OpenRouter's configured model, bypassing {@code cluster.brainiac.provider}.
   * See {@link OpenRouterService}.
   */
  OPENROUTER("openrouter"),
  /**
   * Directly selects the Anthropic cloud provider, bypassing {@code cluster.brainiac.provider}. See
   * {@link AnthropicCloudService}.
   */
  ANTHROPIC("anthropic"),
  /**
   * Asks a panel of models at once and has a judge write one answer from theirs; only by name,
   * never chosen by the classifier. See {@link FusionRouteHandler}.
   */
  FUSION("fusion"),
  /** Defers routing to {@link net.blantz.airouter.classifier.PromptClassifier} at dispatch time. */
  AUTO("auto");

  private final String key;

  Role(final String key) {
    this.key = key;
  }

  /**
   * Returns the routing category string used by {@link CategoryRouter#route}.
   *
   * @return the lowercase routing key (e.g. {@code "plan"}, {@code "code"})
   */
  public String key() {
    return key;
  }

  /**
   * Returns the role whose {@link #key()} is {@code key}, or {@code null} when none is.
   *
   * @param key a routing category (may be {@code null})
   * @return the matching role, or {@code null}
   */
  public static @Nullable Role fromKey(final @Nullable String key) {
    for (final Role role : values()) {
      if (role.key.equals(key)) return role;
    }
    return null;
  }
}
