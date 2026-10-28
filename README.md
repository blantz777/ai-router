# Ai-router — Private AI Cluster Router

Spring Boot application that is the single entry point for all AI clients on the LAN. It accepts
**OpenAI, Anthropic, Ollama, and Gemini** wire formats, routes each request to the right
LangChain4j agent on the right cluster node, and exposes MCP tools to Claude Code.

Runs on the M1 Ultra 128GB Mac Studio at `defiant.blantz.net:8080` (moved from the M4 Mini on 2026-10-27).

## Run

```bash
./gradlew bootJar      # build build/libs/ai-router-0.0.1-SNAPSHOT.jar
./run.sh               # launch with the required JVM flags (native-access + gRPC Netty)
```

Always use `run.sh` (not a bare `java -jar`) — two embedded native libraries (ONNX Runtime,
gRPC Netty shaded) need JVM flags that can't live in the JAR manifest. See **CLAUDE.md**.

## Architecture (at a glance)

- **Wire protocols** (Anthropic/OpenAI/Ollama/Gemini controllers + services) come from the
  `com.lantz:frontend-protocols` library; routing is implemented here by `ClusterService`
  (a `DispatchService`) and `ClusterConfig` (a `LocalConfig`).
- **MCP** server/client come from `com.lantz:mcpserver` / `com.lantz:mcpclient`.
- Agents (Planner, Coder, Critics, RAG, Fast, Strong) are LangChain4j `@AiService`s wired to
  Ollama nodes; RAG retrieval is backed by Qdrant.
- **Agent Skills** dropped under `src/main/resources/skills/<name>/SKILL.md` are loaded at
  startup, advertised in the chat system prompt, and exposed via an `activate_skill` MCP tool
  (dormant when no skills are present). See **CLAUDE.md** for the activation caveat.

## Build quality gates

`./gradlew build` runs Spotless (google-java-format), PMD, the test suite, and a JaCoCo
verification requiring **LINE ≥ 0.95 AND BRANCH ≥ 0.95** (`AiRouterApplication` and the
`agents/` package are excluded from the JaCoCo class scope). The OWASP dependency-check
plugin is configured but opt-in only (`./gradlew dependencyCheckAnalyze`), not wired into
`build`.

The suite (556 tests) currently clears the gate (~0.99 line / 0.95 branch). `./gradlew bootJar`
produces the deployable artifact without running the gate.

The authoritative, detailed documentation for this project is **[CLAUDE.md](CLAUDE.md)**; design
notes live under [`documentation/`](documentation/).

## Exploring the codebase

This project has an [Understand Anything](https://github.com/Egonex-AI/Understand-Anything)
knowledge graph checked into `.ua/`, mapping its architecture, layers, and a guided tour of the
source. To browse it, run:

```bash
npx https://github.com/Egonex-AI/Understand-Anything/releases/latest/download/understand-anything-viewer.tgz /path/to/Ai-router
```

This starts a local dashboard server and prints a one-time tokenized URL to open in your
browser (the token is generated fresh per run, so there's no fixed link to bookmark here).
