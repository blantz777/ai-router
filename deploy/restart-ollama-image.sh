#!/bin/bash
# Restarts the image-only Ollama on :11435 (login agent com.lantz.ollama-image).
exec "$(dirname "$0")/../../cluster-build/ops/restart-service.sh" com.lantz.ollama-image \
  http://localhost:11435/api/tags 'ollama-image/Ollama.app/.*ollama serve'
