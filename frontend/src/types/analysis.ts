// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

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
}
