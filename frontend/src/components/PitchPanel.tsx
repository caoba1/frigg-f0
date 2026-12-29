// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

import React, { useRef, useEffect, useState } from 'react';
import { debugLog } from '../utils/debug';
import { colors, PITCH_AXIS_MIN_HZ, PITCH_AXIS_MAX_HZ, PITCH_CANVAS_HEIGHT_PX, DEFAULT_PITCH_MODE, PLOT_LEFT_PX, panelHeaderRowStyle, panelTitleStyle, radioGroupStyle, radioGroupLabelStyle, radioOptionStyle } from '../config/uiConfig';
import { FRAME_HOP_SEC, SESSION_DURATION_SEC } from '../config/processingConfig';
import { strings } from '../config/strings';

type PitchResult = { pitchHz: number, energy: number } | null;

interface PitchPanelProps {
  pitchResults?: PitchResult[];
  pitches?: Array<{ time: number; pitchHz: number }>;
  lastAnalyzedFrame?: number;
  playbackFrame?: number;
  showNeedle?: boolean;
  needleFrac?: number | null;
  windowSeconds?: number;
  minFreq?: number;
  maxFreq?: number;
  pitchMode?: 'peak' | 'yin' | 'rnd';
  setPitchMode?: React.Dispatch<React.SetStateAction<'peak' | 'yin' | 'rnd'>>;
}

const PitchPanel: React.FC<PitchPanelProps> = ({
  pitchResults = [],
  pitches = [],
  lastAnalyzedFrame = -1,
  playbackFrame = -1,
  showNeedle = true,
  needleFrac = null,
  windowSeconds = SESSION_DURATION_SEC,
  minFreq = PITCH_AXIS_MIN_HZ,
  maxFreq = PITCH_AXIS_MAX_HZ,
  pitchMode = DEFAULT_PITCH_MODE,
  setPitchMode,
}) => {
  // pitchMode and setter can be provided by parent (CallManager via App)
  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const frameDuration = FRAME_HOP_SEC; // one "frame" = one analysis hop (see config/processingConfig.ts)
  const WINDOW_SECONDS = SESSION_DURATION_SEC;
  const freqToY = (freq: number, h: number) => {
    const f = Math.max(minFreq, Math.min(maxFreq, freq));
    const range = maxFreq - minFreq;
    const frac = range > 0 ? (f - minFreq) / range : 0;
    return Math.round((1 - frac) * h);
  };

  // Full redraw every time: the window scrolls with playback, so a point drawn once and
  // never revisited (the old incremental/accumulation approach) would be skipped forever
  // if it fell outside the window on the frame it first arrived.
  // Layout: a fixed left margin (PLOT_LEFT_PX, shared with WaveformPanel so both
  // panels share one time origin) is reserved for the Hz labels, drawn right-aligned
  // inside it, never over the grid. Hz ticks are round values (0, 200, ..., 1000)
  // and time ticks are 0/2/4/6 s, so no two labels ever compete for the same space.
  // The bottom 18px are reserved for the time labels: frequencies map over h - 18,
  // so the 0 Hz line never touches them.
  useEffect(() => {
    const cnv = canvasRef.current;
    if (!cnv) return;
    const dpr = window.devicePixelRatio || 1;
    const rect = cnv.getBoundingClientRect();
    const w = Math.round(rect.width);
    const h = Math.round(rect.height);

    cnv.width = Math.round(w * dpr);
    cnv.height = Math.round(h * dpr);
    cnv.style.width = `${w}px`;
    cnv.style.height = `${h}px`;

    const vctx = cnv.getContext('2d');
    if (!vctx) return;
    vctx.setTransform(dpr, 0, 0, dpr, 0, 0);

    // fixed window: always draw frequency vs the 0-6s range, no scrolling/accumulation
    const playbackSec = (typeof playbackFrame === 'number' && playbackFrame >= 0) ? playbackFrame * frameDuration : -1;
    const startSec = 0;
    const endSec = WINDOW_SECONDS;
    const plotW = Math.max(0, w - PLOT_LEFT_PX);
    const plotH = Math.max(0, h - 18); // bottom strip reserved for the time labels
    const timeToX = (t: number) => PLOT_LEFT_PX + ((t - startSec) / WINDOW_SECONDS) * plotW;

    // background + grid
    vctx.clearRect(0, 0, w, h);
    vctx.fillStyle = colors.canvasBackground;
    vctx.fillRect(0, 0, w, h);
    vctx.font = '11px sans-serif';

    // time ticks along the bottom of the plot area (0, 2, 4, 6 s)
    vctx.strokeStyle = colors.gridLine;
    vctx.lineWidth = 1;
    vctx.fillStyle = colors.tickText;
    for (const t of [0, 2, 4, 6]) {
      if (t > WINDOW_SECONDS) continue;
      const xTick = timeToX(t);
      vctx.beginPath();
      vctx.moveTo(xTick, h - 1);
      vctx.lineTo(xTick, h - 8);
      vctx.stroke();
      vctx.textAlign = t === 0 ? 'left' : 'center';
      vctx.fillText(`${t}s`, t === 0 ? xTick + 2 : xTick, h - 5);
    }
    vctx.textAlign = 'left';

    // Hz ticks on the y-axis at round values, labels right-aligned in the margin
    for (const freq of [0, 200, 400, 600, 800, 1000]) {
      if (freq > maxFreq) continue;
      const yTick = freqToY(freq, plotH);
      vctx.strokeStyle = colors.gridLine;
      vctx.beginPath();
      vctx.moveTo(PLOT_LEFT_PX, yTick + 0.5);
      vctx.lineTo(w, yTick + 0.5);
      vctx.stroke();
      vctx.fillStyle = colors.tickText;
      vctx.textAlign = 'right';
      vctx.fillText(`${freq} Hz`, PLOT_LEFT_PX - 6, Math.max(10, yTick - 2));
    }
    vctx.textAlign = 'left';

    // draw every point currently inside the window, not just newly-arrived ones
    let prev: { x: number; y: number } | null = null;
    for (const p of pitches) {
      if (!p || p.time < startSec || p.time > endSec) { prev = null; continue; }
      const x = timeToX(p.time);
      const y = freqToY(p.pitchHz, plotH);
      if (prev) {
        vctx.strokeStyle = colors.pitchLine;
        vctx.lineWidth = 1.5;
        vctx.beginPath();
        vctx.moveTo(prev.x, prev.y);
        vctx.lineTo(x, y);
        vctx.stroke();
      }
      vctx.fillStyle = colors.pitchDot;
      vctx.beginPath();
      vctx.arc(x, y, 2, 0, Math.PI * 2);
      vctx.fill();
      debugLog(`[PitchPanel] added pitch ${p.pitchHz} at ${p.time}`);
      prev = { x, y };
    }

    // draw playback needle: prefer needleFrac if provided (global alignment)
    let pxMarker: number | null = null;
    if (typeof needleFrac === 'number' && isFinite(needleFrac)) {
      pxMarker = Math.round(PLOT_LEFT_PX + needleFrac * plotW);
    } else if (playbackSec >= 0) {
      pxMarker = Math.round(timeToX(playbackSec));
    }
    if (pxMarker !== null && showNeedle) {
      vctx.strokeStyle = colors.playbackNeedle;
      vctx.lineWidth = 1;
      vctx.beginPath();
      vctx.moveTo(pxMarker + 0.5, 0);
      vctx.lineTo(pxMarker + 0.5, h);
      vctx.stroke();
    }
    debugLog('[PitchPanel] draw', { pitchesLen: pitches.length, startSec, endSec, pxMarker });
  }, [pitches, playbackFrame, needleFrac, minFreq, maxFreq, showNeedle]);

  const hasPitches = pitches.length > 0;

  return (
    <div style={{ border: `1px solid ${colors.panelBorder}`, borderRadius: 10, padding: 16, background: colors.panelBackground, position: 'relative' }}>
      <div style={panelHeaderRowStyle}>
        <div style={panelTitleStyle}>{strings.pitchPanel.heading}</div>
        <div role="group" aria-label={strings.pitchPanel.groupLabel} style={radioGroupStyle}>
          <span style={radioGroupLabelStyle}>{strings.pitchPanel.groupLabel}</span>
          <label style={radioOptionStyle}>
            <input type="radio" style={{ accentColor: colors.blue[500] }} name="pitch-mode" checked={pitchMode === 'peak'} onChange={() => setPitchMode && setPitchMode('peak')} /> {strings.pitchPanel.modePeak}
          </label>
          <label style={radioOptionStyle}>
            <input type="radio" style={{ accentColor: colors.blue[500] }} name="pitch-mode" checked={pitchMode === 'yin'} onChange={() => setPitchMode && setPitchMode('yin')} /> {strings.pitchPanel.modeYin}
          </label>
          <label style={radioOptionStyle}>
            <input type="radio" style={{ accentColor: colors.blue[500] }} name="pitch-mode" checked={pitchMode === 'rnd'} onChange={() => setPitchMode && setPitchMode('rnd')} /> {strings.pitchPanel.modeOwn}
          </label>
        </div>
      </div>
      <div style={{ position: 'relative', marginBottom: 8 }}>
        <canvas
          ref={canvasRef}
          role="img"
          aria-label={strings.pitchPanel.canvasLabel}
          style={{ display: 'block', borderRadius: 6, width: '100%', height: PITCH_CANVAS_HEIGHT_PX }}
        />
        {!hasPitches && (
          <div style={{ position: 'absolute', top: 0, bottom: 0, left: PLOT_LEFT_PX, right: 0, display: 'flex', alignItems: 'center', justifyContent: 'center', color: colors.mutedText, fontSize: 14, textAlign: 'center', padding: '0 16px', pointerEvents: 'none' }}>
            {strings.pitchPanel.emptyNotice}
          </div>
        )}
      </div>
    </div>
  );
};

export default PitchPanel;
