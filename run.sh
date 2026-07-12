#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# run.sh — production launch wrapper for ai-router
#
# Runs the fat JAR with JVM flags required by two embedded native libraries:
#
#   ONNX Runtime (onnxruntime-1.20.0)
#     Calls java.lang.System::load to unpack and load its bundled .dylib/.so.
#     --enable-native-access=ALL-UNNAMED suppresses the JVM's module-system
#     warning and prevents the call from being blocked in a future release.
#
#   gRPC Netty shaded (grpc-netty-shaded-1.73.0 / Netty 4.1.x)
#     PlatformDependent0 acquires sun.misc.Unsafe and calls objectFieldOffset()
#     for its own atomic field-updater optimisations. objectFieldOffset is
#     terminally deprecated in Java 21+ (will eventually be removed).
#     gRPC's Maven Shade Plugin relocates the system property name together with
#     the class names, so the correct property is:
#       io.grpc.netty.shaded.io.netty.noUnsafe   (NOT io.netty.noUnsafe)
#     Confirmed by inspecting constant pool entry #83 of PlatformDependent0.class
#     inside grpc-netty-shaded-1.73.0.jar. With the correct name, Netty never
#     acquires Unsafe and objectFieldOffset() is never called.
#
#   LangChain4j HTTP client SPI (langchain4j 1.x+)
#     Both langchain4j-http-client-spring-restclient (via langchain4j-ollama-spring-boot-starter)
#     and langchain4j-http-client-jdk (transitively via langchain4j-mcp) are on the classpath.
#     LangChain4j refuses to auto-select between them and throws IllegalStateException when
#     building any OllamaChatModel. -Dlangchain4j.http.clientBuilderFactory pins it to the JDK
#     implementation explicitly.
#
# JAR discovery order (no argument given):
#   1. ai-router-*.jar in the same directory as this script  ← deployed scenario
#   2. build/libs/ai-router-*.jar next to this script        ← dev / gradle bootJar
#
# Usage:
#   ./run.sh                          # auto-discovers JAR (see above)
#   ./run.sh -d                       # enable remote debugging on port 5005 (suspends until debugger attaches)
#   ./run.sh --server.port=9090       # pass Spring Boot properties as extra args
#   ./run.sh -d --server.port=9090    # combine debug and Spring Boot properties
# ---------------------------------------------------------------------------
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# ── Remote debug flag (-d [port]) ────────────────────────────────────────────
# -d enables JDWP remote debugging.  The JVM suspends at startup and waits for
# a debugger to attach before running any application code — useful for catching
# issues that occur during Spring context initialization.
# Default port: 5005 (the IntelliJ / VS Code default).
DEBUG_FLAGS=()
if [[ "${1:-}" == "-d" ]]; then
    shift
    DEBUG_PORT=5005
    DEBUG_FLAGS=(
        "-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=*:${DEBUG_PORT}"
    )
    echo "Remote debugging enabled — listening on port ${DEBUG_PORT} (suspend=y)"
    echo "Attach your debugger before the application starts."
fi
# ── JAR discovery ─────────────────────────────────────────────────────────────
# Deployed scenario: JAR in same directory as script.
# Dev scenario: JAR in build/libs/ next to this script (gradle bootJar).
JAR="$(ls -1 $SCRIPT_DIR/ai-router-*.jar 2>/dev/null | tail -1)"
if [[ -z "$JAR" ]]; then
    echo "ERROR: No JAR found." >&2
    echo "  Looked in: $SCRIPT_DIR" >&2
    echo "  Run './gradlew bootJar' first, or pass the JAR path as the first argument." >&2
    exit 1
fi

if [ -e $SCRIPT_DIR/router.log ]
then
	rm -f $SCRIPT_DIR/router.log.last
	mv $SCRIPT_DIR/router.log $SCRIPT_DIR/router.log.last
fi


if [ -e $SCRIPT_DIR/pid ]
then
	pid=`cat $SCRIPT_DIR/pid`
	if ps -p $pid >/dev/null
	then
		echo Killing running process....
		kill -KILL `cat $SCRIPT_DIR/pid` 2>/dev/null
		sleep 2
	fi
	rm -f $SCRIPT_DIR/pid
fi

echo "Starting: $JAR"

exec java \
    --enable-native-access=ALL-UNNAMED \
    -Dio.grpc.netty.shaded.io.netty.noUnsafe=true \
    -Dlangchain4j.http.clientBuilderFactory=dev.langchain4j.http.client.jdk.JdkHttpClientBuilderFactory \
    "${DEBUG_FLAGS[@]+"${DEBUG_FLAGS[@]}"}" \
    -jar "$JAR" "$@" 2>&1 >$SCRIPT_DIR/router.log &

pid=$!
echo $pid >$SCRIPT_DIR/pid
