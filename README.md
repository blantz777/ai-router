# Ai-router — Private AI Cluster Router

![Ai-router: clients on one side, models on the other, the router between, with RAG, MCP tools, node queues and a cloud gate](docs/banner.svg)

Spring Boot 4.2.0 application that is the single entry point for all AI clients on the LAN. It accepts
**OpenAI, Anthropic, Ollama, and Gemini** wire formats, routes each request to the right
LangChain4j agent on the right cluster node, and exposes MCP tools to Claude Code.

![Ai-router overview: clients in four wire formats call the router, which routes each request to an agent and queues every call to the cluster's model nodes, knowledge stores and tool servers](documentation/images/ai-router-overview.svg)

Runs on the M1 Ultra 128GB Mac Studio at `defiant.blantz.net:8080` as the launchd system daemon
`net.blantz.ai-router`. Hosts and models per role come from `~/git/ai/cluster-build/config/cluster.properties`.

## Run

```bash
cd ~/git/ai/cluster-build
./check-all.sh ai-router           # Spotless, PMD, tests, coverage (libraries built from source)
./gradlew :ai-router:bootJar       # build ../Ai-router/build/libs/ai-router-0.0.1-SNAPSHOT.jar
cd ~/git/ai/Ai-router && ./run.sh     # launch with the required JVM flags (native-access + gRPC Netty)
```

Deploy with `./deploy.sh` (checks, builds, copies to `~/ai-env/router`, installs `cluster.properties`,
then `./restart.sh`); restart alone with `./restart.sh`.

Always use `run.sh` (not a bare `java -jar`) — two embedded native libraries (ONNX Runtime,
gRPC Netty shaded) need JVM flags that can't live in the JAR manifest. See **CLAUDE.md**, "Build & run".

## Architecture (at a glance)

- **Wire protocols** (Anthropic/OpenAI/Ollama/Gemini controllers + services) come from the
  `net.blantz:frontend-protocols` library; routing is implemented here by `ClusterService`
  (the library's `ChatBackend` SPI) and `ClusterConfig` (the router's own `LocalConfig`).
- **MCP** server/client come from `net.blantz:mcpserver` (on the official MCP Java SDK) /
  `net.blantz:mcpclient` (on `langchain4j-mcp`).
- Agents (Planner, Coder, Critics, RAG, Fast, Strong) are LangChain4j `@AiService`s wired to
  Ollama nodes; RAG retrieval is backed by Qdrant (contract shared via `net.blantz:rag-common`).
- The Spock chat app and the Mealie recipe helper are separate services (`~/git/ai/spock`,
  `~/git/ai/mealie-helper`); the router only redirects `/chat` and `/mealie` to them.
- **Agent Skills** dropped under `src/main/resources/skills/<name>/SKILL.md` are loaded at
  startup, advertised in the chat system prompt, and exposed via an `activate_skill` MCP tool
  (dormant when no skills are present). See `documentation/reference/tools.md`, "Agent Skills", for the activation caveat.
  git-agent keeps its own copies of the skills it uses
  (`git-agent/src/main/resources/skills/`): **a change to a skill in one location must be made in
  both.**

## Build quality gates

`./gradlew check` (conventions from `../build-logic`) runs Spotless (google-java-format), PMD, the test suite, and a JaCoCo
verification requiring **LINE ≥ 0.95 AND BRANCH ≥ 0.95** (`AiRouterApplication` and the
`agents/` package are excluded from the JaCoCo class scope). The OWASP dependency-check
plugin is configured but opt-in only (`./gradlew dependencyCheckAnalyze`), not wired into
`build`.

`./gradlew bootJar` produces the deployable artifact without running the gate.

The authoritative, detailed documentation for this project is **[CLAUDE.md](CLAUDE.md)**; design
notes live under [`documentation/`](documentation/), and dated change history in
[`documentation/HISTORY.md`](documentation/HISTORY.md).

## Exploring the codebase

This project has an [Understand Anything](https://github.com/Egonex-AI/Understand-Anything)
knowledge graph checked into `.ua/`, mapping its architecture, layers, and a guided tour of the
source. To browse it, run:

```bash
npx https://github.com/Egonex-AI/Understand-Anything/releases/latest/download/understand-anything-viewer.tgz /path/to/Ai-router
```

This starts a local dashboard server and prints a one-time tokenized URL to open in your
browser (the token is generated fresh per run, so there's no fixed link to bookmark here).

## Licence

This project is licensed under the GNU General Public License, version 3 or later (GPL-3.0-or-later). See [LICENSE](LICENSE).
