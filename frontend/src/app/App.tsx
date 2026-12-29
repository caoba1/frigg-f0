// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

import React, { useState, useRef, useEffect } from 'react';
import WaveformPanel from '../components/WaveformPanel';
import PitchPanel from '../components/PitchPanel';
import RecordButton from '../components/RecordButton';
import ConfigPanel from '../components/ConfigPanel';
import DebugLog from '../components/DebugLog';
import {debugLog} from '../utils/debug';
import { traceEvent } from '../utils/debug';
import useCallManager from '../components/CallManager';
import type { SyncLight } from '../components/CallManager';
import { FRAME_HOP_SEC, SESSION_DURATION_SEC } from '../config/processingConfig';
import { NEEDLE_SMOOTHING_TAU_MS, WAVEFORM_EMIT_INTERVAL_MS } from '../config/uiConfig';
import { colors } from '../config/uiConfig';
import { strings } from '../config/strings';


// Fallback pitch/rate config now lives solely in CallManager.tsx (useCallManager defaults).
// Pass an `opts` object here only if you need to override those defaults for this app instance.

const App: React.FC = () => {
  const [waveform, setWaveform] = useState<Float32Array | null>(null);
  const [displayMode, setDisplayMode] = useState<'wave' | 'spec'>('wave');
  // playbackUrl is owned here (not inside RecordButton) so the debug tools
  // rendered next to the DebugLog can act on the current recording too.
  const [playbackUrl, setPlaybackUrl] = useState<string | null>(null);

  // managed by call manager

  const [playbackFrame, setPlaybackFrame] = useState<number>(-1);
  const [needleFrac, setNeedleFrac] = useState<number | null>(null);
  const rawNeedleRef = useRef<number | null>(null);
  const smoothedRef = useRef<number | null>(null);
  const lastEmitRef = useRef<number | null>(null);
  const wsRef = React.useRef<any | null>(null);

  const { frames, apiAvailable, apDead, registerRequest, resolveRequest, reset, mode: pitchMode, setMode: setPitchMode } = useCallManager();

  // The single status light (Carlos, 2026-12-29), derived from the frame
  // registry and API reachability: red when the API is unreachable, yellow
  // while the needle has reached a frame whose OQ output is still pending,
  // green when everything the needle has passed is resolved (needle in
  // sync), blue when the API is available and nothing is in flight. Red
  // also when the Vigilante's mark has latched (apDead): the API answers,
  // but the AP behind it has been declared dead — the light and the
  // status line say so plainly while the mark stands (2026-12-29).
  const needleTimeSec = playbackFrame >= 0 ? playbackFrame * FRAME_HOP_SEC : -1;
  const syncLight: SyncLight = apDead
    ? 'apdead'
    : apiAvailable === false
    ? 'noapi'
    : (playbackFrame >= 0 && frames.some(f => f.state === 'pending' && f.timeSec <= needleTimeSec + 1e-9))
      ? 'waiting'
      : (frames.length > 0 || playbackFrame >= 0)
        ? 'insync'
        : 'api';
  // The end-of-playback line speaks of gaps when the registry holds a
  // dummy (the OQ declared that frame lost) or a frame still pending that
  // never resolved: at close, an eternal pending is also a hole in the
  // story, and the closing line reuses the same existing gaps phrase for
  // it (failure loop, recommendation (b), approved by Carlos 2026-12-29).
  // This only feeds the closing line — the sync light's semantics are
  // not touched.
  const hasGaps = frames.some(f => f.state === 'dummy' || f.state === 'pending');

  // smoothing loop for needle fraction (exponential smoothing)
  useEffect(() => {
    const TAU_MS = NEEDLE_SMOOTHING_TAU_MS;
    let raf = 0;
    let last = performance.now();
    function step(now: number) {
      const dt = Math.max(0, now - last);
      last = now;
      const raw = rawNeedleRef.current;
      if (typeof raw === 'number' && isFinite(raw)) {
        if (smoothedRef.current == null) smoothedRef.current = raw;
        else {
          const alpha = 1 - Math.exp(-dt / TAU_MS);
          smoothedRef.current = smoothedRef.current + alpha * (raw - smoothedRef.current);
        }
        const cur = smoothedRef.current;
        const prev = lastEmitRef.current;
        if (prev == null || Math.abs(prev - cur) > 1e-4) {
          lastEmitRef.current = cur;
          setNeedleFrac(cur);
        }
      }
      raf = requestAnimationFrame(step);
    }
    raf = requestAnimationFrame(step);
    return () => cancelAnimationFrame(raf);
  }, []);

  const handleSetWaveform = (w: Float32Array | null) => {
    debugLog('[App]', 'setWaveform called with', w ? w.length : null);
    setWaveform(w);
    // reset the frame registry for a fresh recording
    reset();
  };

  // Force the needle to snap to a value instantly, bypassing the smoothing loop.
  // Use this for hard resets (e.g. auto-stop at 6s) so the needle doesn't glide back.
  const forceNeedleReset = React.useCallback((frac: number = 0) => {
    rawNeedleRef.current = frac;
    smoothedRef.current = frac;
    lastEmitRef.current = frac;
    setNeedleFrac(frac);
  }, []);

  // Needle seek (fourth batch, req. 1–2): the needle governs during
  // playback. A needle move in EITHER panel lands here and moves the one
  // master position: the local needle state snaps to the target at once,
  // and the seek request goes to RecordButton, whose <audio> element is
  // the clock — it applies the position and re-syncs WaveSurfer from it,
  // so both panels' needles always read the same position. The target is
  // clamped just short of the session end: landing exactly on it would
  // trip the playback limit reset in RecordButton instead of seeking.
  const [seekRequest, setSeekRequest] = useState<{ timeSec: number; nonce: number } | null>(null);
  const seekNonceRef = useRef(0);
  const handleSeek = React.useCallback((timeSec: number) => {
    if (!isFinite(timeSec)) return;
    const t = Math.max(0, Math.min(SESSION_DURATION_SEC - 0.01, timeSec));
    forceNeedleReset(t / SESSION_DURATION_SEC);
    setPlaybackFrame(t / FRAME_HOP_SEC);
    seekNonceRef.current += 1;
    setSeekRequest({ timeSec: t, nonce: seekNonceRef.current });
  }, [forceNeedleReset]);

  // log playbackFrame changes for debugging
  React.useEffect(() => {
    debugLog('[App] playbackFrame', playbackFrame);
  }, [playbackFrame]);

  // keep the browser tab title in sync with strings.ts (index.html has a static
  // placeholder title that's only visible before JS loads)
  useEffect(() => {
    document.title = strings.appTitle;
  }, []);

  // Debug tools (moved out of the main control row): they act on the current
  // recording but belong with the DebugLog, not with the record/play flow.
  const handleTestPlay = async () => {
    if (!playbackUrl) return;
    try {
      debugLog('[App] testPlay: creating new Audio instance', { playbackUrl });
      const a = new Audio(playbackUrl);
      a.addEventListener('loadedmetadata', () => debugLog('[App] testPlay: loadedmetadata', { duration: a.duration }));
      a.addEventListener('play', () => debugLog('[App] testPlay: play event'));
      a.addEventListener('pause', () => debugLog('[App] testPlay: pause event'));
      a.addEventListener('error', () => debugLog('[App] testPlay: error', a.error));
      const p = a.play();
      if (p && typeof p.then === 'function') {
        await p;
        debugLog('[App] testPlay: play() resolved', { paused: a.paused, currentTime: a.currentTime });
      }
    } catch (e) {
      debugLog('[App] testPlay: play failed', e);
    }
  };

  const debugToolButtonStyle: React.CSSProperties = {
    padding: '6px 10px',
    fontSize: 12,
    borderRadius: 6,
    color: colors.mutedText,
    background: 'transparent',
    border: '1px solid ' + colors.border,
  };

  return (
    <div style={{ maxWidth: 900, margin: '0 auto', padding: '24px 20px 48px', fontFamily: 'sans-serif', display: 'flex', flexDirection: 'column', gap: 16 }}>
      <header>
        <h1 style={{ fontSize: 24, fontWeight: 600, margin: 0 }}>{strings.appTitle}</h1>
        <p style={{ fontSize: 14, color: colors.mutedText, margin: '6px 0 0' }}>{strings.appSubtitle}</p>
      </header>
      <RecordButton
        setWaveform={handleSetWaveform}
        registerRequest={registerRequest}
        resolveRequest={resolveRequest}
        syncLight={syncLight}
        hasGaps={hasGaps}
        apDead={apDead}
        playbackUrl={playbackUrl}
        setPlaybackUrl={setPlaybackUrl}
        onPlaybackFrame={setPlaybackFrame} // updates
        onForceNeedleReset={forceNeedleReset}
        seekRequest={seekRequest}
        onPlay={reset} // clear the pitch panel each time playback (re)starts
        // sync at "timeupdate" WaveSurfer's own cursor
        // playbackFrame (App state) is then passed down to both panels:
        onSyncTime={(t: number) => {
          const ws = wsRef.current;
          try {
            if (ws && typeof ws.getDuration === 'function') {
              const dur = ws.getDuration();
              if (dur && dur > 0) {
                const frac = Math.max(0, Math.min(1, t / dur));
                try {
                  ws.seekTo(frac);

                 } catch (e) { debugLog('[App] ws.seekTo failed', e); }
              }
            }
          } catch (e) {
            debugLog('[App] onSyncTime handler error', e);
          }
        }} />
      <WaveformPanel
        waveform={waveform}
  displayMode={displayMode}
  setDisplayMode={setDisplayMode}
        playbackFrame={playbackFrame}
        onReady={(ws) => { wsRef.current = ws; debugLog('[App] WaveSurfer ready stored'); }}
        onNeedleFrac={(frac) => { rawNeedleRef.current = frac; }}   // raw emitter
        onSeekRequest={handleSeek}
        emitIntervalMs={WAVEFORM_EMIT_INTERVAL_MS}
        showNeedle={true} />
      <PitchPanel
        frames={frames}
        playbackFrame={playbackFrame}
        needleFrac={needleFrac}    // <-- new
        pitchMode={pitchMode}
        setPitchMode={setPitchMode}
        onSeek={handleSeek}
        showNeedle={true} />
      <ConfigPanel />
      <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
        <DebugLog />
        <div style={{ display: 'flex', gap: 8, alignItems: 'center', flexWrap: 'wrap' }}>
          <button
            style={{ ...debugToolButtonStyle, opacity: playbackUrl ? 1 : 0.5, cursor: playbackUrl ? 'pointer' : 'not-allowed' }}
            onClick={() => { if (playbackUrl) window.open(playbackUrl, '_blank'); }}
            disabled={!playbackUrl}
          >
            {strings.recordButton.openInNewTab}
          </button>
          <button
            style={{ ...debugToolButtonStyle, opacity: playbackUrl ? 1 : 0.5, cursor: playbackUrl ? 'pointer' : 'not-allowed' }}
            onClick={handleTestPlay}
            disabled={!playbackUrl}
          >
            {strings.recordButton.testPlay}
          </button>
        </div>
      </div>
    </div>
  );
};

export default App;
