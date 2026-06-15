# Ai-router — Private AI Cluster Router

Spring Boot application that is the single entry point for all AI clients on the LAN. It accepts
**OpenAI, Anthropic, Ollama, and Gemini** wire formats, routes each request to the right
LangChain4j agent on the right cluster node, and exposes MCP tools to Claude Code.

Runs on the M4 Mini at `10.0.1.251:8080`.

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

## Build quality gates

`./gradlew build` runs Spotless (google-java-format), PMD, the test suite, and a JaCoCo
verification requiring **LINE ≥ 0.95 AND BRANCH ≥ 0.95**.

> **Note:** application-level coverage is currently well below that bar (≈0.59 line / 0.43 branch),
> so `build` fails on the coverage gate today. Use `./gradlew bootJar` to produce the deployable
> artifact, and `./gradlew test` to run the suite (151 tests).

The authoritative, detailed documentation for this project is **[CLAUDE.md](CLAUDE.md)**; design
notes live under [`documentation/`](documentation/).
