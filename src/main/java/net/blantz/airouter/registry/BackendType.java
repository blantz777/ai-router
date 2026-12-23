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
package net.blantz.airouter.registry;

/**
 * Protocol family of a backend source.
 *
 * <p>Determines how the {@link BackendRegistry} discovers available models and how {@code
 * ClusterService} dispatches requests to the backend.
 *
 * <ul>
 *   <li>{@code OLLAMA} — Ollama server; discovery via {@code GET /api/tags}; requests routed
 *       through the appropriate LangChain4j AI service.
 *   <li>{@code OPENAI} — OpenAI-compatible API (Groq, DeepSeek, Together AI, vLLM, LM Studio, real
 *       OpenAI…); discovery via {@code GET /v1/models}; requests forwarded by {@code ProxyService}
 *       with a {@code Bearer} token.
 *   <li>{@code ANTHROPIC} — Anthropic API; discovery via {@code GET /v1/models}; requests forwarded
 *       by {@code ProxyService} with an {@code x-api-key} header.
 *   <li>{@code GEMINI} — Google Gemini API; discovery via {@code GET /v1beta/models}; requests
 *       forwarded by {@code ProxyService} using Gemini wire format.
 * </ul>
 */
public enum BackendType {
  /** Ollama server; discovery via {@code GET /api/tags}; routed through LangChain4j agents. */
  OLLAMA,
  /** OpenAI-compatible API (Groq, DeepSeek, vLLM…); discovery via {@code GET /v1/models}. */
  OPENAI,
  /** Anthropic API; discovery via {@code GET /v1/models}; forwarded with {@code x-api-key}. */
  ANTHROPIC,
  /** Google Gemini API; discovery via {@code GET /v1beta/models}; Gemini wire format. */
  GEMINI
}
