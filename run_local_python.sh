#!/usr/bin/env bash
# frigg
# Copyright (C) 2026 Carlos de Obaldia Pastor
# SPDX-License-Identifier: AGPL-3.0-or-later
#
# Configuración local 2 de 2: frontend (5173) + backend Python (8080).
# Un solo comando: ./run_local_python.sh   (Ctrl+C para parar todo)
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
LOG_DIR="$ROOT/.run_local_logs"
mkdir -p "$LOG_DIR"

if curl -s -o /dev/null --max-time 2 http://127.0.0.1:8080/; then
  echo "[run_local_python] El puerto 8080 ya responde: hay otro backend corriendo (¿el de Java?). Páralo primero." >&2
  exit 1
fi

echo "[run_local_python] Backend Python -> http://127.0.0.1:8080 (log: .run_local_logs/backend-python.log)"
USER_VENV="/media/caoba/vault/pypenvs/frigg/bin/activate"
if [ -f "$USER_VENV" ]; then
  (cd "$ROOT/backend" && . "$USER_VENV" && python3 app.py >"$LOG_DIR/backend-python.log" 2>&1) &
else
  (cd "$ROOT/backend" && python3 app.py >"$LOG_DIR/backend-python.log" 2>&1) &
fi
BACKEND_PID=$!

echo "[run_local_python] Frontend -> http://127.0.0.1:5173 (log: .run_local_logs/frontend.log)"
(cd "$ROOT/frontend" && npm run dev >"$LOG_DIR/frontend.log" 2>&1) &
FRONTEND_PID=$!

cleanup() {
  echo "[run_local_python] Parando backend y frontend..."
  kill "$BACKEND_PID" "$FRONTEND_PID" 2>/dev/null || true
}
trap cleanup EXIT INT TERM

echo "[run_local_python] Abre http://127.0.0.1:5173 en Firefox. Ctrl+C para parar."
wait
