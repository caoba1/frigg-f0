#!/usr/bin/env bash
# frigg
# Copyright (C) 2026 Carlos de Obaldia Pastor
# SPDX-License-Identifier: AGPL-3.0-or-later
#
# Configuración local 1 de 2: frontend (5173) + backend Java (8080).
# Un solo comando: ./run_local_java.sh   (Ctrl+C para parar todo)
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
LOG_DIR="$ROOT/.run_local_logs"
mkdir -p "$LOG_DIR"
JAR="$ROOT/backend-java/target/frigg-backend-0.1.0.jar"
JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk-amd64}"
[ -x "$JAVA_HOME/bin/java" ] || JAVA_HOME=""

if curl -s -o /dev/null --max-time 2 http://127.0.0.1:8080/; then
  echo "[run_local_java] El puerto 8080 ya responde: hay otro backend corriendo (¿el de Python?). Páralo primero." >&2
  exit 1
fi

if [ ! -f "$JAR" ]; then
  echo "[run_local_java] No hay jar todavía, compilando el backend Java..."
  (cd "$ROOT/backend-java" && if [ -n "$JAVA_HOME" ]; then JAVA_HOME="$JAVA_HOME" mvn -q package -DskipTests; else mvn -q package -DskipTests; fi)
fi

echo "[run_local_java] Backend Java -> http://127.0.0.1:8080 (log: .run_local_logs/backend-java.log)"
if [ -n "$JAVA_HOME" ]; then
  "$JAVA_HOME/bin/java" -jar "$JAR" >"$LOG_DIR/backend-java.log" 2>&1 &
else
  java -jar "$JAR" >"$LOG_DIR/backend-java.log" 2>&1 &
fi
BACKEND_PID=$!

echo "[run_local_java] Frontend -> http://127.0.0.1:5173 (log: .run_local_logs/frontend.log)"
(cd "$ROOT/frontend" && npm run dev >"$LOG_DIR/frontend.log" 2>&1) &
FRONTEND_PID=$!

cleanup() {
  echo "[run_local_java] Parando backend y frontend..."
  kill "$BACKEND_PID" "$FRONTEND_PID" 2>/dev/null || true
}
trap cleanup EXIT INT TERM

echo "[run_local_java] Abre http://127.0.0.1:5173 en Firefox. Ctrl+C para parar."
wait
