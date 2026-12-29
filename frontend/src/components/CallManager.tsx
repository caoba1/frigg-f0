// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

import { useCallback, useRef, useState } from 'react';
import { debugLog, traceEvent } from '../utils/debug';
import { MAX_FRAMES_PER_SESSION, OQ_FRAME_TIMEOUT_MS } from '../config/processingConfig';
import { DEFAULT_PITCH_MODE } from '../config/uiConfig';
import type { FrameSlot, PitchMethod } from '../types/analysis';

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
// - A 'data' slot also keeps each pitch method's own estimate when the
//   result carried one (fourth batch, req. 3): the three point sets live in
//   the registry, and the radio selection only chooses which set is drawn
//   in color — it never filters what is stored.

export type FrameOutcome =
  | {
      kind: 'data';
      pitchHz: number | null;
      harmonicEnergy?: number;
      // Per-method estimates carried by the same result, when the backend
      // serves them (fourth batch, req. 3). Each is independent: a method
      // with no estimate for this frame is simply absent here.
      series?: { peak?: number; yin?: number; aa?: number };
    }
  // A dummy output. `apDead` carries the Vigilante's mark when the
  // backend put it on this dummy's result: the AP has been declared dead
  // (Carlos's decision, 2026-12-29). The frame's own fate is the same
  // dummy either way — the mark is session health, not frame data.
  | { kind: 'dummy'; apDead?: boolean }
  // The request itself failed. `httpStatus` present means the API answered
  // (so it is reachable); absent means a network-level failure.
  | { kind: 'error'; httpStatus?: number };

// The single status light (Carlos, 2026-12-29): green = everything up to
// date, needle in sync; yellow = waiting; blue = API available; red = no
// API available. 'apdead' is also red, but it means something else: the
// API answered and its Vigilante declared the AP dead (2026-12-29).
// Derived in App from the registry + API reachability + the mark latch.
export type SyncLight = 'insync' | 'waiting' | 'api' | 'noapi' | 'apdead';

function parseSeq(frameId: string): number | null {
  const m = /(\d+)$/.exec(frameId);
  return m ? parseInt(m[1], 10) : null;
}

export default function useCallManager() {
  const [frames, setFrames] = useState<FrameSlot[]>([]);
  const [apiAvailable, setApiAvailable] = useState<boolean | null>(null);
  // The Vigilante's mark, latched for the session: once any dummy arrives
  // carrying `apDead`, the AP is dead for the rest of the session (the
  // backend's declaration is final — a dead AP does not come back), and
  // App shows the red light and the honest status line while it stands.
  const [apDead, setApDead] = useState(false);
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
    if (outcome.kind === 'dummy' && outcome.apDead) {
      // The Vigilante's mark latches even if this particular slot was
      // already final: the mark speaks of the AP's health, not of this
      // frame's fate (which the discard rule below still governs).
      setApDead(true);
      debugLog('[callmanager] Vigilante mark received: the AP has been declared dead', { frameId, seq });
      traceEvent({ kind: 'frame_ap_dead', seq });
    }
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
      framesRef.current.set(seq, { ...rec, state: 'dummy', pitchHz: undefined, harmonicEnergy: undefined, pitchPeakHz: undefined, pitchYinHz: undefined, pitchAaHz: undefined });
      traceEvent({ kind: 'frame_dummy', seq, apDead: outcome.apDead === true });
    } else {
      const valid = typeof outcome.pitchHz === 'number' && isFinite(outcome.pitchHz) && outcome.pitchHz > 0;
      const series = outcome.series ?? {};
      const hasSeries = typeof series.peak === 'number' || typeof series.yin === 'number' || typeof series.aa === 'number';
      // A frame is 'data' when the result carries any pitch at all — the
      // primary pitchHz or any single method's estimate; it is 'nodata'
      // only when the backend answered and found no pitch by any method.
      framesRef.current.set(seq, (valid || hasSeries)
        ? {
            ...rec,
            state: 'data',
            pitchHz: valid ? (outcome.pitchHz as number) : undefined,
            harmonicEnergy: outcome.harmonicEnergy,
            pitchPeakHz: series.peak,
            pitchYinHz: series.yin,
            pitchAaHz: series.aa,
          }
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
    setApDead(false);
  }, []);

  // pitch mode state: which of the three point sets is the colored one
  // (fourth batch, req. 3). Display selection only — every method's points
  // are kept in the registry regardless of the selection.
  const [mode, setMode] = useState<PitchMethod>(DEFAULT_PITCH_MODE);

  return { frames, apiAvailable, apDead, registerRequest, resolveRequest, reset, mode, setMode };
}
