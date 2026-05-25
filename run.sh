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
# JAR discovery order (no argument given):
#   1. ai-router-*.jar in the same directory as this script  ← deployed scenario
#   2. build/libs/ai-router-*.jar next to this script        ← dev / gradle bootJar
#
# Usage:
#   ./run.sh                          # auto-discovers JAR (see above)
#   ./run.sh /path/to/ai-router.jar   # explicit JAR path as first argument
#   ./run.sh --server.port=9090       # pass Spring Boot properties as extra args
# ---------------------------------------------------------------------------
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# Locate the JAR.
# Priority 1: explicit path passed as first argument.
# Priority 2: JAR sitting next to this script (deployed scenario — scp jar + run.sh together).
# Priority 3: build/libs/ next to this script (development scenario — gradle bootJar).
if [[ "${1:-}" == *.jar ]]; then
    JAR="$1"
    shift
else
    JAR="$(ls -1 "$SCRIPT_DIR"/ai-router-*.jar 2>/dev/null | tail -1)"
    if [[ -z "$JAR" ]]; then
        JAR="$(ls -1 "$SCRIPT_DIR"/build/libs/ai-router-*.jar 2>/dev/null | tail -1)"
    fi
    if [[ -z "$JAR" ]]; then
        echo "ERROR: No JAR found." >&2
        echo "  Looked in: $SCRIPT_DIR  and  $SCRIPT_DIR/build/libs/" >&2
        echo "  Run './gradlew bootJar' first, or pass the JAR path as the first argument." >&2
        exit 1
    fi
fi

echo "Starting: $JAR"

exec java \
    --enable-native-access=ALL-UNNAMED \
    -Dio.grpc.netty.shaded.io.netty.noUnsafe=true \
    -jar "$JAR" "$@"
