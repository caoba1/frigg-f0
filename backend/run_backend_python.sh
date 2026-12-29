#!/usr/bin/env bash
# frigg
# Copyright (C) 2026 Carlos de Obaldia Pastor
# SPDX-License-Identifier: AGPL-3.0-or-later
#
# Launch ONLY the Python (Flask) backend, on the same port and with the same
# defaults as the Java backend (backend-java/), so the two are interchangeable
# behind the frontend's /api proxy (127.0.0.1:8080). For frontend + backend
# together use ../run_local.sh instead.
#
# Configuration: every variable below is one the Python code already reads
# (config_interface.py / config_processing.py). Anything already set in the
# environment wins; the defaults here only fill the gaps. See .env.example
# for the full list with explanations.

set -euo pipefail

BACKEND_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$BACKEND_DIR"

LOG_DIR="$BACKEND_DIR/logs"
mkdir -p "$LOG_DIR"
LOG_FILE="$LOG_DIR/backend_python.log"

# --- configuration (defaults aligned with backend-java/) --------------------
export FLASK_PORT="${FLASK_PORT:-8080}"              # app.py listen port (config_interface.py)
export DEBUG="${DEBUG:-False}"                       # Flask debug/reloader (config_interface.py)
export MAX_AUDIO_SIZE_MB="${MAX_AUDIO_SIZE_MB:-10}"  # request size cap, MB (config_interface.py)
export AUDIO_TIMEOUT_SECONDS="${AUDIO_TIMEOUT_SECONDS:-5}" # declared in config_interface.py
export ENERGY_THRESHOLD="${ENERGY_THRESHOLD:-0.02}"  # RMS floor for pitch detection (config_processing.py)
export MIN_PITCH_HZ="${MIN_PITCH_HZ:-80}"            # pitch range low end (config_processing.py)
export MAX_PITCH_HZ="${MAX_PITCH_HZ:-1000}"          # pitch range high end (config_processing.py)
export FRAME_WINDOW_MS="${FRAME_WINDOW_MS:-60}"      # analysis window; mirrored in frontend processingConfig.ts
export FRAME_HOP_MS="${FRAME_HOP_MS:-40}"            # analysis hop; mirrored in frontend processingConfig.ts

# --- interpreter: Carlos's frigg venv when present, else system python3 -----
USER_VENV="/media/caoba/vault/pypenvs/frigg"
if [ -f "$USER_VENV/bin/activate" ]; then
	# shellcheck disable=SC1091
	. "$USER_VENV/bin/activate"
	echo "[run_backend_python] venv: $USER_VENV"
else
	echo "[run_backend_python] venv not found at $USER_VENV, using system python3"
fi

echo "[run_backend_python] python backend on http://127.0.0.1:${FLASK_PORT} -> $LOG_FILE"
echo "[run_backend_python] FLASK_PORT=$FLASK_PORT DEBUG=$DEBUG MAX_AUDIO_SIZE_MB=$MAX_AUDIO_SIZE_MB ENERGY_THRESHOLD=$ENERGY_THRESHOLD MIN_PITCH_HZ=$MIN_PITCH_HZ MAX_PITCH_HZ=$MAX_PITCH_HZ"

# Foreground when attached to a terminal (Ctrl-C stops it, output on screen);
# under nohup / redirection the same stream lands in the log file.
if [ -t 1 ]; then
	exec python3 app.py
else
	exec python3 -u app.py >>"$LOG_FILE" 2>&1
fi
