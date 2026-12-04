package com.lantz.airouter.service;

import org.jspecify.annotations.Nullable;

/** Routing roles that the cluster can dispatch to. */
public enum Role {
  /** Routes to {@link com.lantz.airouter.agents.PlannerAgent}. */
  PLAN("plan"),
  /** Routes to {@link com.lantz.airouter.agents.CoderAgent}. */
  CODE("code"),
  /**
   * Routes to parallel {@link com.lantz.airouter.agents.Critic1Agent} and {@link
   * com.lantz.airouter.agents.Critic2Agent}.
   */
  REVIEW("review"),
  /** Routes to {@link com.lantz.airouter.agents.RagAgent}. */
  RAG("rag"),
  /** Routes to {@link com.lantz.airouter.agents.StrongAgent}. */
  STRONG("brainiac"),
  /** Falls through to {@link com.lantz.airouter.agents.FastAgent}. */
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
   * Directly selects the Anthropic cloud provider, bypassing {@code cluster.brainiac.provider}. See
   * {@link AnthropicCloudService}.
   */
  ANTHROPIC("anthropic"),
  /** Defers routing to {@link com.lantz.airouter.classifier.PromptClassifier} at dispatch time. */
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
