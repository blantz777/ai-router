#!/bin/bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 Brian Lantz

# Restarts the image-only Ollama on :11435 (login agent net.blantz.ollama-image).
exec "$(dirname "$0")/../../cluster-build/ops/restart-service.sh" net.blantz.ollama-image \
  http://localhost:11435/api/tags 'ollama-image/Ollama.app/.*ollama serve'
