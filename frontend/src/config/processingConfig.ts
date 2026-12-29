// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

/**
 * Audio processing / DSP configuration — the single source of truth for
 * sample rate, sliding-window pitch-analysis framing, session length, and
 * pitch-result fallback/timeout behavior.
 *
 * For presentation-only settings (colors, panel sizes, animation timing) see
 * uiConfig.ts instead.
 *
 * FRAME_WINDOW_MS / FRAME_HOP_MS are mirrored in
 * backend/config_processing.py — keep both sides in sync if you change these.
 */

export const SAMPLE_RATE = 48000;

// Length of each analysis window sent to the backend for a single pitch estimate.
export const FRAME_WINDOW_MS = 60;
// Step between the start of consecutive windows. Windows overlap (hop < window),
// and this is also the spacing between points plotted in the pitch display —
// one point per hop.
export const FRAME_HOP_MS = 40;
// Derived: how much consecutive windows overlap.
export const FRAME_OVERLAP_MS = FRAME_WINDOW_MS - FRAME_HOP_MS;

export const FRAME_WINDOW_SEC = FRAME_WINDOW_MS / 1000;
export const FRAME_HOP_SEC = FRAME_HOP_MS / 1000;

export const FRAME_WINDOW_SAMPLES = Math.round(SAMPLE_RATE * FRAME_WINDOW_SEC);
export const FRAME_HOP_SAMPLES = Math.round(SAMPLE_RATE * FRAME_HOP_SEC);

// Single enforced session length — recording auto-stops here, playback loops
// back to 0 here, and both panels render exactly this many seconds of
// timeline. Previously duplicated as MAX_RECORDING_TIME, MAX_PLAYBACK_SEC,
// DISPLAY_SECONDS and WINDOW_SECONDS across three different files.
export const SESSION_DURATION_SEC = 6;
export const SESSION_DURATION_MS = SESSION_DURATION_SEC * 1000;

// Output-queue timing, mirrored from the backend (OQ_FRAME_TIMEOUT_SECONDS
// in backend-java PipelineConfig): the drawer and the OQ wait the same X.
// The frontend NEVER declares a frame lost on its own — the only loss
// declaration is the OQ's dummy output. This timer only marks a frame as
// long-waiting in the frame registry (RF-11); it produces no pitch point.
// (The old CallManager fallback — a timeout that invented a point with
// PITCH_FALLBACK_HZ — is derogated by RF-07 and has been removed.)
export const OQ_FRAME_TIMEOUT_MS = 2000;

// Draw-queue / frame-registry bound (RF-16): a session lasts
// SESSION_DURATION_SEC with one frame per hop, so the registry can never
// hold more than this many frames. Registrations beyond it are refused and
// noted in the debug log instead of growing without limit.
export const MAX_FRAMES_PER_SESSION = Math.floor(SESSION_DURATION_SEC / FRAME_HOP_SEC);
