// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

// The three pitch methods whose point sets the history display shows
// (Carlos, 2026-12-29, fourth batch): 'peak' = spectral peaks, 'yin' = YIN,
// 'rnd' = the house estimator ACF-AMDF-HE ("ACF-AMDF-HE" in strings.ts,
// short name AA; Carlos's definitive name, 2026-12-29 — an interim name,
// ACF-ZCR, was superseded the same day; it is not called "Propio"). The key
// is a legacy name kept so stored state and the radio group don't churn.
export type PitchMethod = 'peak' | 'yin' | 'rnd';

// Mirrors backend/schemas.py FrameAnalysisResult — keep both in sync manually
// whenever the backend response shape changes.
export interface FrameAnalysisResult {
  pitchHz: number | null;
  energy: number;
  harmonicEnergy: number;
  detected: boolean;
  error?: string;
  // Set only on the OQ's dummy payload (backend-java AnalysisResult):
  // the frame's real result did not arrive within the OQ timeout.
  dummy?: boolean;
  // The Vigilante's mark (backend-java, Carlos's decision 2026-12-29):
  // set only on a dummy emitted AFTER the backend's Vigilante declared
  // the AP (Audio Processor) dead. Absent on real results and on dummies
  // emitted before the declaration — a merely slow AP never produces it.
  apDead?: boolean;
  // Per-method estimates for the same frame (Carlos, 2026-12-29, fourth
  // batch, requirement 3): each field is that method's OWN estimate for this
  // frame, or null/absent when the method produced none. CONTRACT STATUS:
  // neither backend serves these yet — both return only the single merged
  // `pitchHz` (Python: YIN→autocorrelation→zero-crossing chain; Java:
  // autocorrelation→zero-crossing; a spectral-peaks estimator does not exist
  // in either). The frontend reads them when present and never derives one
  // method's value from another's. See the loop report for the exact
  // dependency handed to the backend loop.
  pitchPeakHz?: number | null;
  pitchYinHz?: number | null;
  pitchAaHz?: number | null;
}

// One slot of the frontend frame registry (RF-03): the single source that
// feeds the drawing. Keyed by sequence number; `state` is final once it
// leaves 'pending' (RF-22) — a later output for the same sequence never
// reopens it (RF-05).
export type FrameSlotState = 'pending' | 'data' | 'nodata' | 'dummy';
export interface FrameSlot {
  seq: number;
  timeSec: number;
  state: FrameSlotState;
  pitchHz?: number;
  harmonicEnergy?: number;
  // Per-method point sets for the history display (fourth batch, req. 3).
  // Present only when the backend result carried that method's own estimate
  // for this frame (or, for 'rnd' only, via the documented legacy bridge in
  // RecordButton when the result carried no per-method field at all).
  pitchPeakHz?: number;
  pitchYinHz?: number;
  pitchAaHz?: number;
}
