#!/usr/bin/env bash
# frigg
# Copyright (C) 2026 Carlos de Obaldia Pastor
# SPDX-License-Identifier: AGPL-3.0-or-later
#
# HTTP smoke test for the Java backend with curl: boots the server on a
# scratch port, checks the /api/analyze_frame contract the frontend uses
# (400 without data, 400 with bad base64, 200 with a real 440 Hz WAV), and
# shuts it down. Useful where a JVM HTTP client cannot be used for the
# check (e.g. Flummi's VM, whose egress proxy cuts JVM sockets).
#
# Usage: ./smoke_http.sh [port]     (default port 18080)
set -euo pipefail

cd "$(dirname "$0")"
PORT="${1:-18080}"
BASE="http://127.0.0.1:${PORT}/api/analyze_frame"

if [ ! -d target/classes ]; then
    mvn -q -DskipTests compile
fi

FLASK_PORT="${PORT}" java -cp target/classes frigg.backend.FriggBackendServer &
SERVER_PID=$!
trap 'kill ${SERVER_PID} 2>/dev/null || true' EXIT

for _ in $(seq 1 50); do
    if curl -s -o /dev/null -m 2 "http://127.0.0.1:${PORT}/" 2>/dev/null; then
        break
    fi
    sleep 0.2
done

fail() { echo "SMOKE FAIL: $1" >&2; exit 1; }

# 1. Missing data -> 400 with the reference error message.
OUT=$(curl -s -m 10 -w $'\n%{http_code}' -X POST "${BASE}" \
    -H 'Content-Type: application/json' -d '{"frame_id":"file_frame_0"}')
echo "${OUT}" | grep -q "Missing frame_id or data" || fail "case 1 body: ${OUT}"
echo "${OUT}" | tail -1 | grep -q '^400$' || fail "case 1 status: ${OUT}"
echo "ok 1: missing data -> 400"

# 2. Invalid base64 -> 400.
OUT=$(curl -s -m 10 -w $'\n%{http_code}' -X POST "${BASE}" \
    -H 'Content-Type: application/json' \
    -d '{"frame_id":"file_frame_1","data":"!!!not-base64!!!"}')
echo "${OUT}" | grep -q "Invalid base64" || fail "case 2 body: ${OUT}"
echo "${OUT}" | tail -1 | grep -q '^400$' || fail "case 2 status: ${OUT}"
echo "ok 2: invalid base64 -> 400"

# 3. A real 440 Hz WAV -> 200, detected, pitch near 440.
REQ=$(python3 -c "
import base64, io, json, math, struct, wave
buf = io.BytesIO()
w = wave.open(buf, 'wb'); w.setnchannels(1); w.setsampwidth(2); w.setframerate(44100)
w.writeframes(b''.join(struct.pack('<h', int(0.5 * 32767 * math.sin(2 * math.pi * 440 * i / 44100))) for i in range(22050)))
w.close()
print(json.dumps({'frame_id': 'file_frame_2', 'data': base64.b64encode(buf.getvalue()).decode(), 'filetype': 'audio/wav'}))
")
OUT=$(curl -s -m 15 -w $'\n%{http_code}' -X POST "${BASE}" \
    -H 'Content-Type: application/json' -d "${REQ}")
echo "${OUT}" | tail -1 | grep -q '^200$' || fail "case 3 status: ${OUT}"
echo "${OUT}" | grep -q '"frame_id":"file_frame_2"' || fail "case 3 frame_id: ${OUT}"
echo "${OUT}" | grep -q '"detected":true' || fail "case 3 detected: ${OUT}"
echo "${OUT}" | grep -Eq '"pitchHz":4[34][0-9]' || fail "case 3 pitch: ${OUT}"
echo "${OUT}" | grep -q '"acfZcr"' || fail "case 3 series key acfZcr: ${OUT}"
echo "${OUT}" | grep -Eq '"pitchAcfZcrHz":4[34][0-9]' || fail "case 3 pitchAcfZcrHz: ${OUT}"
echo "ok 3: 440 Hz WAV -> 200, detected, pitch ~440, ACF-ZCR series served as acfZcr / pitchAcfZcrHz"

echo "SMOKE OK"
