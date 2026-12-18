#!/bin/bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 Brian Lantz

# Checks and rebuilds every piece (libraries → mcpsample → router), copies run.sh to ~/ai-env/router;
# cluster-build/ops/activate.sh puts the jar there (keeping the previous releases), restarts the router and
# smoke-tests it (a failure rolls back). --rollback / --list: see below. SKIP_CHECKS=1 skips the checks.
# Any failed step stops the script, so a stale jar is never copied or restarted. Redirect output to a file; never pipe it (see run.sh).
set -euo pipefail

# --rollback: the previous release, restarted and smoke-tested; --list: the releases kept.
case "${1:-}" in --rollback | --list) exec "$(dirname "$0")/../cluster-build/ops/activate.sh" router "$1" ;; esac

[[ -s "$HOME/.sdkman/bin/sdkman-init.sh" ]] && set +u && source "$HOME/.sdkman/bin/sdkman-init.sh" && set -u

export JAVA_HOME=/Users/brian/.sdkman/candidates/java/current
export PATH=$JAVA_HOME/bin:$PATH

GIT="$(cd "$(dirname "$0")/.." && pwd)"
ROUTER_HOME=/Users/brian/ai-env/router

# Builds through the composite build in ../cluster-build: the libraries come straight from the
# sibling repos' source, so there's no publishToMavenLocal step and no build order to get wrong.
cd "$GIT/cluster-build"
if [[ "${SKIP_CHECKS:-0}" != 1 ]]; then
  # Spotless, PMD, tests and coverage for the router and everything it is built from.
  ./check-all.sh mcp-api mcpclient frontend-protocols rag-common cloud-chat app-commons mcpsample ai-router
fi
# mcpsample's jar is a resource of the router: build and copy it in before building the router.
./gradlew :mcpsample:clean :mcpsample:bootJar
mkdir -p "$GIT/Ai-router/src/main/resources/mcp"
cp "$GIT"/mcpsample/build/libs/mcpsample-*.jar "$GIT/Ai-router/src/main/resources/mcp/"
./gradlew :ai-router:clean :ai-router:bootJar
cp "$GIT/Ai-router/run.sh" "$ROUTER_HOME/"
# Cluster topology (hosts, models, num_ctx), read by the router and git-agent at startup.
mkdir -p "$HOME/ai-env/cluster"
cp "$GIT/cluster-build/config/cluster.properties" "$HOME/ai-env/cluster/cluster.properties"

# Release, restart through launchd (restart.sh), smoke test, roll back on failure.
"$GIT/cluster-build/ops/activate.sh" router "$GIT/Ai-router/build/libs/ai-router-0.0.1-SNAPSHOT.jar"
