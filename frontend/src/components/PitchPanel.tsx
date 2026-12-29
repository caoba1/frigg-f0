// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

import React, { useRef, useEffect, useState } from 'react';
import { debugLog } from '../utils/debug';
import { colors, PITCH_AXIS_MIN_HZ, PITCH_AXIS_MAX_HZ, PITCH_CANVAS_HEIGHT_PX, DEFAULT_PITCH_MODE, PLOT_LEFT_PX, panelHeaderRowStyle, panelTitleStyle, radioGroupStyle, radioGroupLabelStyle, radioOptionStyle } from '../config/uiConfig';
import { FRAME_HOP_SEC, SESSION_DURATION_SEC } from '../config/processingConfig';
import { strings } from '../config/strings';
import type { FrameSlot, PitchMethod } from '../types/analysis';

type PitchResult = { pitchHz: number, energy: number } | null;

interface PitchPanelProps {
  pitchResults?: PitchResult[];
  // The frame registry (RF-03), already in sequence order: the only source
  // this panel draws from. A slot is drawn as pitch points ('data': one per
  // method that produced an estimate for the frame), as nothing ('nodata':
  // the backend answered, no pitch), or as the gray waiting mark
  // ('pending' / 'dummy').
  frames?: FrameSlot[];
  lastAnalyzedFrame?: number;
  playbackFrame?: number;
  showNeedle?: boolean;
  needleFrac?: number | null;
  windowSeconds?: number;
  minFreq?: number;
  maxFreq?: number;
  // Which of the three point sets is drawn in color (fourth batch, req. 3);
  // the other two stay visible in muted gray.
  pitchMode?: PitchMethod;
  setPitchMode?: React.Dispatch<React.SetStateAction<PitchMethod>>;
  // Needle seek (fourth batch, req. 1–2): pressing or dragging on the plot
  // moves the needle, and the needle governs the playback position. Called
  // with the seek target in seconds on the shared time axis.
  onSeek?: (timeSec: number) => void;
}

const PitchPanel: React.FC<PitchPanelProps> = ({
  pitchResults = [],
  frames = [],
  lastAnalyzedFrame = -1,
  playbackFrame = -1,
  showNeedle = true,
  needleFrac = null,
  windowSeconds = SESSION_DURATION_SEC,
  minFreq = PITCH_AXIS_MIN_HZ,
  maxFreq = PITCH_AXIS_MAX_HZ,
  pitchMode = DEFAULT_PITCH_MODE,
  setPitchMode,
  onSeek,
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

    // Time-per-pixel, kept explicit (Carlos, 2026-12-29): one pixel on the x
    // axis represents exactly this many seconds. A frame slot is one hop
    // wide, so its mark spans FRAME_HOP_SEC / secondsPerPixel pixels — this
    // is what decides what and how many pixels get drawn for a waiting or
    // dummy stretch.
    const secondsPerPixel = plotW > 0 ? WINDOW_SECONDS / plotW : 0;
    const slotWidthPx = secondsPerPixel > 0 ? FRAME_HOP_SEC / secondsPerPixel : 0;

    // The needle's time, from the same source the needle is drawn with.
    const needleSec = (typeof needleFrac === 'number' && isFinite(needleFrac))
      ? needleFrac * WINDOW_SECONDS
      : playbackSec;

    // Draw the registry in sequence order (RF-02, RF-12).
    //
    // Gray marks first: 'pending' and 'dummy' slots draw a segment on the
    // baseline across exactly the slot's pixel width — it carries no
    // frequency, so it invents no data. For a dummy the mark is final
    // (RF-22); for a pending slot it is replaced by the real points as soon
    // as the OQ output lands. 'nodata' slots draw nothing: the backend
    // answered and found no pitch.
    const baselineY = freqToY(minFreq, plotH);
    for (const slot of frames) {
      if (!slot || slot.timeSec < startSec || slot.timeSec > endSec) continue;
      if (slot.state === 'pending' || slot.state === 'dummy') {
        const x = timeToX(slot.timeSec);
        vctx.strokeStyle = colors.pendingMark;
        vctx.lineWidth = 2;
        vctx.beginPath();
        vctx.moveTo(x, baselineY + 0.5);
        vctx.lineTo(x + slotWidthPx, baselineY + 0.5);
        vctx.stroke();
      }
    }

    // The three point sets (fourth batch, req. 3): every method's points are
    // visible in the history; only the radio-selected set is drawn in color
    // (dots joined into a contour), the other two stay in the muted gray of
    // the existing scale. Each set is read from its own slot field — a set
    // has a point exactly where its method produced an estimate for that
    // frame, nowhere else. The selected contour joins only an immediately
    // preceding slot that also carries the selected method's value, so it
    // breaks across any gap and never interpolates over one (RF-06, RF-07).
    const methodFields: { key: PitchMethod; field: 'pitchPeakHz' | 'pitchYinHz' | 'pitchAcfZcrHz' }[] = [
      { key: 'peak', field: 'pitchPeakHz' },
      { key: 'yin', field: 'pitchYinHz' },
      { key: 'rnd', field: 'pitchAcfZcrHz' },
    ];
    let needlePitch: { hz: number; y: number } | null = null;
    // muted sets first, selected set last so the color sits on top
    for (const { key, field } of [...methodFields.filter(m => m.key !== pitchMode), ...methodFields.filter(m => m.key === pitchMode)]) {
      const selected = key === pitchMode;
      let prev: { x: number; y: number; seq: number } | null = null;
      for (const slot of frames) {
        if (!slot || slot.timeSec < startSec || slot.timeSec > endSec) { prev = null; continue; }
        const value = slot.state === 'data' ? slot[field] : undefined;
        if (typeof value !== 'number') { prev = null; continue; }
        const x = timeToX(slot.timeSec);
        const y = freqToY(value, plotH);
        if (selected) {
          if (prev && slot.seq === prev.seq + 1) {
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
          prev = { x, y, seq: slot.seq };
          if (needleSec >= slot.timeSec && needleSec < slot.timeSec + frameDuration) {
            needlePitch = { hz: value, y };
          }
        } else {
          vctx.fillStyle = colors.gray[400];
          vctx.beginPath();
          vctx.arc(x, y, 1.5, 0, Math.PI * 2);
          vctx.fill();
          prev = null;
        }
      }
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
      // Numeric readout on the needle (Carlos, 2026-12-29: "SÍ va"): the
      // selected method's pitch for the frame the needle is currently on,
      // in whole Hz, drawn beside the needle with the existing tick text
      // style. Dummy and waiting slots never produce a readout (RF-10),
      // and neither does a frame where the selected method found nothing.
      if (needlePitch) {
        const label = `${Math.round(needlePitch.hz)} Hz`;
        vctx.font = '11px sans-serif';
        vctx.fillStyle = colors.tickText;
        const labelY = Math.max(10, Math.min(plotH - 4, needlePitch.y - 8));
        if (pxMarker + 8 + 44 <= w) {
          vctx.textAlign = 'left';
          vctx.fillText(label, pxMarker + 6, labelY);
        } else {
          vctx.textAlign = 'right';
          vctx.fillText(label, pxMarker - 6, labelY);
        }
        vctx.textAlign = 'left';
      }
    }
    debugLog('[PitchPanel] draw', { framesLen: frames.length, startSec, endSec, pxMarker });
  }, [frames, playbackFrame, needleFrac, minFreq, maxFreq, showNeedle, pitchMode]);

  const hasPitches = frames.some(f => f.state === 'data'
    && (typeof f.pitchPeakHz === 'number' || typeof f.pitchYinHz === 'number' || typeof f.pitchAcfZcrHz === 'number' || typeof f.pitchHz === 'number'));

  // Movable needle (fourth batch, req. 2): press or drag on the plot seeks.
  // The x→time conversion is the same one the drawing uses — PLOT_LEFT_PX
  // margin, then time-per-pixel across the shared 0..WINDOW_SECONDS axis —
  // so the needle lands exactly where the pointer is. Seeks go up to App,
  // which moves the master clock; this panel's needle then follows from
  // the same playback position as the waveform's (req. 1).
  const draggingRef = useRef(false);
  const seekFromClientX = (clientX: number) => {
    const cnv = canvasRef.current;
    if (!cnv || !onSeek) return;
    const rect = cnv.getBoundingClientRect();
    const plotW = Math.max(0, rect.width - PLOT_LEFT_PX);
    if (plotW <= 0) return;
    const frac = (clientX - rect.left - PLOT_LEFT_PX) / plotW;
    onSeek(Math.max(0, Math.min(WINDOW_SECONDS, frac * WINDOW_SECONDS)));
  };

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
          onPointerDown={onSeek ? (e) => {
            draggingRef.current = true;
            try { e.currentTarget.setPointerCapture(e.pointerId); } catch { /* ignore */ }
            seekFromClientX(e.clientX);
          } : undefined}
          onPointerMove={onSeek ? (e) => { if (draggingRef.current) seekFromClientX(e.clientX); } : undefined}
          onPointerUp={onSeek ? () => { draggingRef.current = false; } : undefined}
          onPointerCancel={onSeek ? () => { draggingRef.current = false; } : undefined}
          style={{ display: 'block', borderRadius: 6, width: '100%', height: PITCH_CANVAS_HEIGHT_PX, cursor: onSeek ? 'pointer' : undefined, touchAction: onSeek ? 'none' : undefined }}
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
