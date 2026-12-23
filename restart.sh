#!/bin/bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 Brian Lantz

# Restarts the router (launchd daemon net.blantz.ai-router, or ~/ai-env/router/run.sh when the daemon
# isn't installed) and waits for /api/status. Redirect output to a file; never pipe it.
exec "$(dirname "$0")/../cluster-build/ops/restart-service.sh" net.blantz.ai-router \
  http://localhost:8080/api/status 'ai-router-.*\.jar' "$HOME/ai-env/router/run.sh"
