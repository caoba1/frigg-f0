// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

import { useCallback, useRef, useState } from 'react';
import { debugLog, traceEvent } from '../utils/debug';
import { MAX_FRAMES_PER_SESSION, OQ_FRAME_TIMEOUT_MS } from '../config/processingConfig';
import { DEFAULT_PITCH_MODE } from '../config/uiConfig';
import type { FrameSlot } from '../types/analysis';

// Frame pipeline state for the frontend, against the backend's AFB/OQ
// architecture (see requisitos-frontend-20261229.md):
//
// - Every sent frame is registered by sequence number (RF-01, RF-03). The
//   registry is the ONLY source that feeds the drawing; components never
//   draw straight from a network response.
// - Responses may resolve in any order; the registry keeps them keyed by
//   sequence and consumers read them in sequence order (RF-02).
// - The frontend NEVER invents a pitch point and NEVER declares a frame
//   lost: the old per-request timeout that plotted a fallback value is
//   derogated (RF-07). The only loss declaration is the OQ's dummy output,
//   which arrives as the response itself. A local timer set to the same X
//   as the OQ's (OQ_FRAME_TIMEOUT_MS) only marks a frame long-waiting
//   (RF-11).
// - A slot's state is final once resolved (RF-22): a late or duplicate
//   output for an already-resolved sequence is noted in the debug log and
//   discarded visually (RF-05, RF-21).

export type FrameOutcome =
  | { kind: 'data'; pitchHz: number | null; harmonicEnergy?: number }
  | { kind: 'dummy' }
  // The request itself failed. `httpStatus` present means the API answered
  // (so it is reachable); absent means a network-level failure.
  | { kind: 'error'; httpStatus?: number };

// The single status light (Carlos, 2026-12-29): green = everything up to
// date, needle in sync; yellow = waiting; blue = API available; red = no
// API available. Derived in App from the registry + API reachability.
export type SyncLight = 'insync' | 'waiting' | 'api' | 'noapi';

function parseSeq(frameId: string): number | null {
  const m = /(\d+)$/.exec(frameId);
  return m ? parseInt(m[1], 10) : null;
}

export default function useCallManager() {
  const [frames, setFrames] = useState<FrameSlot[]>([]);
  const [apiAvailable, setApiAvailable] = useState<boolean | null>(null);
  const framesRef = useRef<Map<number, FrameSlot>>(new Map());
  const timeoutHandlesRef = useRef<Map<number, ReturnType<typeof setTimeout>>>(new Map());

  const publish = useCallback(() => {
    setFrames(Array.from(framesRef.current.values()).sort((a, b) => a.seq - b.seq));
  }, []);

  const clearTimer = useCallback((seq: number) => {
    const handle = timeoutHandlesRef.current.get(seq);
    if (handle !== undefined) {
      clearTimeout(handle);
      timeoutHandlesRef.current.delete(seq);
    }
  }, []);

  // Call right before sending a frame to the analyzer. Registers the frame
  // in the registry as 'pending' under its sequence number (RF-01, RF-03).
  const registerRequest = useCallback((frameId: string, timeSec: number) => {
    const seq = parseSeq(frameId);
    if (seq === null) {
      debugLog('[callmanager] registerRequest: frameId without sequence number', { frameId });
      return;
    }
    if (framesRef.current.has(seq)) return; // already registered; never duplicate a sequence
    if (seq >= MAX_FRAMES_PER_SESSION) {
      // RF-16: the registry/draw queue is bounded by the session length.
      debugLog('[callmanager] frame registry full, registration refused', { frameId, seq, limit: MAX_FRAMES_PER_SESSION });
      return;
    }
    framesRef.current.set(seq, { seq, timeSec, state: 'pending' });
    traceEvent({ kind: 'register_frame', seq, timeSec });
    // Same X as the OQ's timer: when it fires, the frame is only marked
    // long-waiting in the debug log (RF-11). It is NOT closed, NOT replaced,
    // and produces no point — the OQ's output (data or dummy) is still the
    // only thing that can resolve it.
    const handle = setTimeout(() => {
      timeoutHandlesRef.current.delete(seq);
      const rec = framesRef.current.get(seq);
      if (rec && rec.state === 'pending') {
        debugLog('[callmanager] frame still waiting for OQ output past the shared X', { frameId, seq, xMs: OQ_FRAME_TIMEOUT_MS });
        traceEvent({ kind: 'frame_long_waiting', seq });
      }
    }, OQ_FRAME_TIMEOUT_MS);
    timeoutHandlesRef.current.set(seq, handle);
    publish();
  }, [publish]);

  // Call when the OQ's output for a registered frame arrives (the POST
  // response IS the OQ output: real result or dummy), or when the request
  // itself fails. An 'error' outcome never resolves the frame (RF-11).
  const resolveRequest = useCallback((frameId: string, outcome: FrameOutcome) => {
    const seq = parseSeq(frameId);
    if (seq === null) {
      debugLog('[callmanager] resolveRequest: frameId without sequence number', { frameId });
      return;
    }
    const rec = framesRef.current.get(seq);
    if (!rec) {
      debugLog('[callmanager] resolveRequest: unknown frameId', { frameId });
      return;
    }
    if (outcome.kind === 'error') {
      // The API answering at all (even with an HTTP error) proves it is
      // reachable; a network-level failure proves the opposite. The frame
      // itself stays pending: only the OQ can close it (RF-11).
      setApiAvailable(outcome.httpStatus !== undefined);
      debugLog('[callmanager] request failed, frame stays pending', { frameId, seq, httpStatus: outcome.httpStatus ?? null });
      traceEvent({ kind: 'frame_request_error', seq, httpStatus: outcome.httpStatus ?? null });
      return;
    }
    setApiAvailable(true);
    if (rec.state !== 'pending') {
      // RF-05 / RF-21 / RF-22: the slot is already final. A late real result
      // behind its dummy (or any duplicate output) never reopens it and
      // never touches the drawing; it is only noted here.
      debugLog('[callmanager] late or duplicate output discarded', { frameId, seq, keptState: rec.state, arrivedKind: outcome.kind });
      traceEvent({ kind: 'frame_output_discarded', seq, keptState: rec.state, arrivedKind: outcome.kind });
      return;
    }
    clearTimer(seq);
    if (outcome.kind === 'dummy') {
      framesRef.current.set(seq, { ...rec, state: 'dummy', pitchHz: undefined, harmonicEnergy: undefined });
      traceEvent({ kind: 'frame_dummy', seq });
    } else {
      const valid = typeof outcome.pitchHz === 'number' && isFinite(outcome.pitchHz) && outcome.pitchHz > 0;
      framesRef.current.set(seq, valid
        ? { ...rec, state: 'data', pitchHz: outcome.pitchHz as number, harmonicEnergy: outcome.harmonicEnergy }
        : { ...rec, state: 'nodata', pitchHz: undefined, harmonicEnergy: outcome.harmonicEnergy });
      traceEvent({ kind: 'frame_data', seq, pitchHz: valid ? outcome.pitchHz : null });
    }
    publish();
  }, [clearTimer, publish]);

  const reset = useCallback(() => {
    timeoutHandlesRef.current.forEach(handle => clearTimeout(handle));
    timeoutHandlesRef.current.clear();
    framesRef.current.clear();
    setFrames([]);
  }, []);

  // pitch mode state (peak | yin | rnd)
  const [mode, setMode] = useState<'peak' | 'yin' | 'rnd'>(DEFAULT_PITCH_MODE);

  return { frames, apiAvailable, registerRequest, resolveRequest, reset, mode, setMode };
}
