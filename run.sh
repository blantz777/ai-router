#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 Brian Lantz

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
#   Final field mutation warning (JDK 26+ only — JEP 500)
#     Jackson deserializes dev.langchain4j.mcp.protocol.McpJsonRpcMessage by reflectively
#     setting its final `jsonrpc` field (FieldProperty), because that class has no matching
#     @JsonCreator constructor. JDK 26 warns on this and will eventually throw instead of
#     mutating. --enable-final-field-mutation=ALL-UNNAMED silences the warning for now; it's
#     only valid on JDK 26+, so it's added conditionally below rather than in the flag list —
#     an unrecognized option would abort startup on JDK 21. This is a langchain4j-mcp issue
#     (worth reporting/watching upstream), not something we can fix on our side.
#
# The JAR: the newest ai-router-*.jar in this script's own directory (where activate.sh puts the
# deployed copy); there is no build/libs fallback and no JAR-path argument.
#
# Usage:
#   ./run.sh                          # runs that JAR
#   ./run.sh -d                       # enable remote debugging on port 5005 (suspends until debugger attaches)
#   ./run.sh -d 5006                  # remote debugging on a custom port
#   ./run.sh --server.port=9090       # pass Spring Boot properties as extra args
#   ./run.sh -d --server.port=9090    # combine debug and Spring Boot properties
#
# Foreground mode (ROUTER_FOREGROUND=1) — used by the launchd daemon
#   deploy/net.blantz.ai-router.plist. Execs java in the foreground (launchd supervises it), skips
#   the pid-file kill logic, and sends stdout+stderr to router.log.
#
#   Why launchd: macOS Local Network privacy exempts launchd daemons and processes attached to a
#   live Terminal/SSH session — but NOT a process left running after its SSH session logs out.
#   Once the session that started the router ended, the kernel (NECP) silently dropped every
#   connection the JVM made to a LAN address ("No route to host"), while loopback and internet
#   traffic kept working. Starting the router from ssh in the background is therefore unreliable.
# ---------------------------------------------------------------------------
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# ── Remote debug flag (-d [port]) ────────────────────────────────────────────
# -d enables JDWP remote debugging.  The JVM suspends at startup and waits for
# a debugger to attach before running any application code — useful for catching
# issues that occur during Spring context initialization.
# Default port: 5005 (the IntelliJ / VS Code default); a number right after -d replaces it.
DEBUG_FLAGS=()
if [[ "${1:-}" == "-d" ]]; then
    shift
    DEBUG_PORT=5005
    if [[ "${1:-}" =~ ^[0-9]+$ ]]; then
        DEBUG_PORT="$1"
        shift
    fi
    DEBUG_FLAGS=(
        "-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=*:${DEBUG_PORT}"
    )
    echo "Remote debugging enabled — listening on port ${DEBUG_PORT} (suspend=y)"
    echo "Attach your debugger before the application starts."
fi
# ── JAR discovery ─────────────────────────────────────────────────────────────
# The JAR in this script's directory (the deployed copy); no other location is tried.
JAR="$(ls -1 $SCRIPT_DIR/ai-router-*.jar 2>/dev/null | tail -1)"
if [[ -z "$JAR" ]]; then
    echo "ERROR: No JAR found." >&2
    echo "  Looked in: $SCRIPT_DIR" >&2
    echo "  Deploy first (./deploy.sh puts the JAR here)." >&2
    exit 1
fi

# Each run's log is also kept as logs/router-<start time>.log for 30 days (cluster-build#20), so
# yesterday's logs survive a day of deploys; router.log and router.log.last stay where they were.
if [ -e $SCRIPT_DIR/router.log ]
then
	mkdir -p "$SCRIPT_DIR/logs"
	cp -p "$SCRIPT_DIR/router.log" \
		"$SCRIPT_DIR/logs/router-$(date -r "$SCRIPT_DIR/router.log" +%Y%m%d-%H%M%S).log" || true
	find "$SCRIPT_DIR/logs" \( -name 'router-*.log' -o -name 'ai-router-access.*.log' \) -mtime +30 \
		-delete 2>/dev/null || true
	rm -f $SCRIPT_DIR/router.log.last
	mv $SCRIPT_DIR/router.log $SCRIPT_DIR/router.log.last
fi


if [[ "${ROUTER_FOREGROUND:-0}" != "1" && -e $SCRIPT_DIR/pid ]]
then
	pid=`cat $SCRIPT_DIR/pid`
	if ps -p $pid >/dev/null
	then
		echo Killing running process....
		kill -KILL "$(cat "$SCRIPT_DIR/pid")" 2>/dev/null
		sleep 2
	fi
	rm -f $SCRIPT_DIR/pid
fi

# ── Final field mutation flag (JDK 26+ only) ─────────────────────────────────
# --enable-final-field-mutation is not a recognized option before JDK 26; passing it on an
# older JDK aborts startup. Detect the running JDK's spec version and only add it when needed.
JAVA_SPEC_VERSION="$(java -XshowSettings:properties -version 2>&1 | awk -F'= ' '/java\.specification\.version/ {print $2}')"
FINAL_FIELD_FLAGS=()
if [[ "${JAVA_SPEC_VERSION%%.*}" =~ ^[0-9]+$ ]] && [[ "${JAVA_SPEC_VERSION%%.*}" -ge 26 ]]; then
    FINAL_FIELD_FLAGS=(--enable-final-field-mutation=ALL-UNNAMED)
fi

echo "Starting: $JAR"

JAVA_CMD=(java
    --enable-native-access=ALL-UNNAMED
    -Dio.grpc.netty.shaded.io.netty.noUnsafe=true
    "${FINAL_FIELD_FLAGS[@]+"${FINAL_FIELD_FLAGS[@]}"}"
    "${DEBUG_FLAGS[@]+"${DEBUG_FLAGS[@]}"}"
    -jar "$JAR" "$@")

if [[ "${ROUTER_FOREGROUND:-0}" == "1" ]]; then
    exec "${JAVA_CMD[@]}" >$SCRIPT_DIR/router.log 2>&1 </dev/null
fi

# Background mode: see the Local Network privacy note at the top — LAN access ends when the SSH
# session that ran this script logs out. stderr now goes to router.log too (it used to go to the
# calling terminal, which also kept a non-interactive `ssh host run.sh` open).
# The JVM also gets its own session and process group (perl's POSIX::setsid — macOS has no
# setsid command), so whatever launched run.sh (a terminal, a tool, a script whose output is
# piped) can exit or be stopped without taking the router down with it. exec keeps the pid.
nohup /usr/bin/perl -MPOSIX -e 'POSIX::setsid(); exec @ARGV or die "exec failed: $!\n"' \
    "${JAVA_CMD[@]}" >$SCRIPT_DIR/router.log 2>&1 </dev/null &

pid=$!
echo $pid >$SCRIPT_DIR/pid
