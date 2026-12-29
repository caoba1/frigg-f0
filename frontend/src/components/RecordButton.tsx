// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

import React, { useState, useRef, useEffect } from 'react';
import { debugLog, traceEvent } from '../utils/debug';
import { colors } from '../config/uiConfig';
import type { FrameOutcome, SyncLight } from './CallManager';
import type { FrameAnalysisResult } from '../types/analysis';
import { SAMPLE_RATE, FRAME_HOP_SEC, FRAME_HOP_SAMPLES, FRAME_WINDOW_SAMPLES, SESSION_DURATION_SEC, SESSION_DURATION_MS } from '../config/processingConfig';
import { strings } from '../config/strings';
// Panels are rendered by the top-level App to avoid duplication
// Utilidad para convertir Float32Array a WAV mono
function encodeWav(samples: Float32Array, sampleRate: number): Uint8Array {
  const buffer = new ArrayBuffer(44 + samples.length * 2);
  const view = new DataView(buffer);
  function writeString(offset: number, str: string) {
    for (let i = 0; i < str.length; i++) view.setUint8(offset + i, str.charCodeAt(i));
  }
  writeString(0, 'RIFF');
  view.setUint32(4, 36 + samples.length * 2, true);
  writeString(8, 'WAVE');
  writeString(12, 'fmt ');
  view.setUint32(16, 16, true);
  view.setUint16(20, 1, true);
  view.setUint16(22, 1, true);
  view.setUint32(24, sampleRate, true);
  view.setUint32(28, sampleRate * 2, true);
  view.setUint16(32, 2, true);
  view.setUint16(34, 16, true);
  writeString(36, 'data');
  view.setUint32(40, samples.length * 2, true);
  for (let i = 0; i < samples.length; i++) {
    let s = Math.max(-1, Math.min(1, samples[i]));
    view.setInt16(44 + i * 2, s < 0 ? s * 0x8000 : s * 0x7FFF, true);
  }
  return new Uint8Array(buffer);
}


interface RecordButtonProps {
  setWaveform?: (w: Float32Array | null) => void;
  // Owned by App so the debug tools next to the DebugLog can use it too.
  playbackUrl: string | null;
  setPlaybackUrl: (url: string | null) => void;
  registerRequest?: (frameId: string, time: number) => void; // call right before sending a frame to the analyzer
  resolveRequest?: (frameId: string, outcome: FrameOutcome) => void; // call once the OQ output arrives (data or dummy), or the request fails
  syncLight?: SyncLight; // the single pipeline status light, derived by App from the frame registry
  hasGaps?: boolean; // the registry holds at least one dummy slot or a frame still pending unresolved (for the plain-language end-of-playback line)
  apDead?: boolean; // the Vigilante's mark has latched: a dummy arrived carrying apDead, i.e. the backend declared the AP dead (Carlos, 2026-12-29)
  onPlaybackFrame?: (frame: number) => void;
  onSyncTime?: (timeSec: number) => void; // notify external visualizer to seek/play
  onForceNeedleReset?: (frac?: number) => void; // hard-reset needle (bypass smoothing)
  onPlay?: () => void; // notify parent that playback is (re)starting, e.g. to clear the pitch panel
  // Needle seek (fourth batch, req. 1–2): the needle governs, so moving it —
  // in either panel — moves the master clock, which is this component's
  // <audio> element. App issues a request with a fresh nonce per seek; the
  // effect below applies it. Play/pause state is left untouched.
  seekRequest?: { timeSec: number; nonce: number } | null;
}

const RecordButton: React.FC<RecordButtonProps> = ({ setWaveform, registerRequest, resolveRequest, syncLight = 'api', hasGaps = false, apDead = false, playbackUrl, setPlaybackUrl, onPlaybackFrame, onSyncTime, onForceNeedleReset, onPlay, seekRequest = null }) => {
  const [recording, setRecording] = useState(false);
  const [playing, setPlaying] = useState(false);
  const [ended, setEnded] = useState(false);
  const [playbackFrame, setPlaybackFrame] = useState<number>(0);
  const [waveformFull, setWaveformFull] = useState<Float32Array | null>(null);
  const [showControls, setShowControls] = useState<boolean>(false);
  const audioRef = useRef<HTMLAudioElement | null>(null);
  const mediaStreamRef = useRef<MediaStream | null>(null);
  const audioCtxRef = useRef<AudioContext | null>(null);
  const sourceRef = useRef<MediaStreamAudioSourceNode | null>(null);
  const processorRef = useRef<ScriptProcessorNode | null>(null);
  const bufferRef = useRef<Float32Array[]>([]);
  const recordTimeout = useRef<number | null>(null);

  const handleClick = async () => {
    if (!recording) {
  debugLog('[RecordButton] handleClick: start recording');
      setRecording(true);
      setPlaybackUrl(null);
      bufferRef.current = [];
      try {
        const stream = await navigator.mediaDevices.getUserMedia({ audio: true });
        mediaStreamRef.current = stream;
        const audioCtx = new (window.AudioContext || (window as any).webkitAudioContext)({ sampleRate: SAMPLE_RATE });
        audioCtxRef.current = audioCtx;
        const source = audioCtx.createMediaStreamSource(stream);
        sourceRef.current = source;
        const processor = audioCtx.createScriptProcessor(2048, 1, 1);
        processorRef.current = processor;
        source.connect(processor);
        processor.connect(audioCtx.destination);

        processor.onaudioprocess = (e) => {
          const input = e.inputBuffer.getChannelData(0);
          bufferRef.current.push(new Float32Array(input));
        };

        // Parar automáticamente después de SESSION_DURATION_MS
        recordTimeout.current = window.setTimeout(() => {
          handleStop();
        }, SESSION_DURATION_MS);
      } catch (err) {
  debugLog('[RecordButton] handleClick: getUserMedia error', err);
        setRecording(false);
      }
    } else {
  debugLog('[RecordButton] handleClick: user requested stop');
    handleStop();
    }
  };

  const handleStop = async () => {
    setRecording(false);
    if (recordTimeout.current) clearTimeout(recordTimeout.current);
    processorRef.current?.disconnect();
    sourceRef.current?.disconnect();
    audioCtxRef.current?.close();
    mediaStreamRef.current?.getTracks().forEach(track => track.stop());

    // Concatenate Float32Array chunks correctly
    let all: Float32Array;
    if (!bufferRef.current || bufferRef.current.length === 0) {
      all = new Float32Array(0);
    } else {
      const totalLen = bufferRef.current.reduce((s, c) => s + c.length, 0);
      all = new Float32Array(totalLen);
      let offset = 0;
      for (const chunk of bufferRef.current) {
        all.set(chunk, offset);
        offset += chunk.length;
      }
    }
    debugLog('[RecordButton] handleStop: concatenated samples', { chunks: bufferRef.current.length, totalLen: all.length });

    if (all.length > 0) {
      setWaveformFull(all);
      if (setWaveform) {
        setWaveform(all);
      }
      // reset sent hops for this newly-recorded waveform
      sentHopsRef.current = new Set();
      lastSentHopRef.current = -1;
  const wavData = encodeWav(all, SAMPLE_RATE);
      // Use exact ArrayBuffer slice for the Uint8Array view
  // Use the Uint8Array returned by encodeWav directly to avoid ArrayBuffer/SharedArrayBuffer typing issues
  const wavCopy = wavData.slice();
  const blob = new Blob([wavCopy], { type: 'audio/wav' });
  const url = URL.createObjectURL(blob);

      // quick WAV header validation using the Uint8Array copy
      try {
        const hdr = wavCopy.subarray(0, 44);
        const s = String.fromCharCode(...hdr.slice(0, 4));
        const s2 = String.fromCharCode(...hdr.slice(8, 12));
        const dataLen = new DataView(wavCopy.buffer, wavCopy.byteOffset + 40, 4).getUint32(0, true);
        const ok = s === 'RIFF' && s2 === 'WAVE' && dataLen > 0 && (dataLen + 44) === wavData.byteLength;
        const info = `hdr=${s}/${s2} dataLen=${dataLen} ok=${ok}`;
        if (ok) {
          setPlaybackUrl(url);
          debugLog('[RecordButton] handleStop: created playbackUrl', url, 'waveformLen', all.length);
        } else {
          debugLog('[RecordButton] handleStop: wav validation failed', info);
        }
      } catch (e) {
        debugLog('[RecordButton] handleStop: wav-validate-exception', e);
      }
    } else {
      setWaveformFull(null);
    }
  };

  // time monitor ... Update playbackFrame from audio element timeupdate
  // The <audio> element fires its native timeupdate event periodically (browser-driven, ~4-66ms depending on browser/OS).
 // This is the only clock — nothing else polls time independently. see App.tsx
  useEffect(() => {
  const audio = audioRef.current;
    if (!audio) return;
    const frameDuration = FRAME_HOP_SEC; // one "frame" = one analysis hop (see config/processingConfig.ts)
  const onTimeUpdate = () => {
    // Stop and reset once we hit the session duration limit
    if (audio.currentTime >= SESSION_DURATION_SEC) {
      audio.pause();               // 1. stop playback
      audio.currentTime = 0;
      setPlaybackFrame(0);

      if (onPlaybackFrame) {
        try { onPlaybackFrame(0); } catch (e) { debugLog('[RecordButton] onPlaybackFrame error', e); }
      }
      try { if (onSyncTime) onSyncTime(0); } catch (e) { debugLog('[RecordButton] onSyncTime error', e); } // 2. reset waveform display (WaveSurfer seekTo 0)
      try { if (onForceNeedleReset) onForceNeedleReset(0); } catch (e) { debugLog('[RecordButton] onForceNeedleReset error', e); } // 3+4. reset pitch display + snap needle to zero
      debugLog('[RecordButton] timeupdate: reached 6s limit, stopped and reset');
      return;
    }
    // Use fractional frame index for smooth needle movement
    const fracFrame = audio.currentTime / frameDuration;
    // debug timeupdate
  debugLog('[RecordButton] timeupdate', { currentTime: audio.currentTime, fracFrame });
    setPlaybackFrame(fracFrame);
    if (onPlaybackFrame) {
  try { onPlaybackFrame(fracFrame); } catch (e) { debugLog('[RecordButton] onPlaybackFrame error', e); }
    }
  // notify external visualizer (WaveSurfer) to sync
  try { if (onSyncTime) onSyncTime(audio.currentTime); } catch (e) { debugLog('[RecordButton] onSyncTime error', e); }
  };
    const onLoaded = () => {
      try {
        debugLog('[RecordButton] loadedmetadata', { duration: audio.duration, readyState: audio.readyState });
      } catch (e) { debugLog('[RecordButton] loadedmetadata error', e); }
    };
    const onError = () => {
      try { debugLog('[RecordButton] audio error', audio.error); } catch (e) { debugLog('[RecordButton] audio error handler failed', e); }
    };

    audio.addEventListener('timeupdate', onTimeUpdate); // add time monitor
    audio.addEventListener('loadedmetadata', onLoaded);
    audio.addEventListener('error', onError as EventListener);
    debugLog('[RecordButton] attached audio listeners', { playbackUrl });
    return () => {
      audio.removeEventListener('timeupdate', onTimeUpdate);
      audio.removeEventListener('loadedmetadata', onLoaded);
      audio.removeEventListener('error', onError as EventListener);
    };
  }, [playbackUrl]);

  // Apply needle seeks to the master clock (fourth batch, req. 1–2). The
  // nonce identifies each request, so dragging the needle fires one apply
  // per step. Setting currentTime makes the element fire timeupdate, which
  // re-runs the normal flow (frame sending catch-up, external sync); the
  // explicit callbacks below cover the paused case, where a seek must move
  // every needle even though no timeupdate-driven frame flow follows.
  const lastSeekNonceRef = useRef<number>(-1);
  useEffect(() => {
    if (!seekRequest || seekRequest.nonce === lastSeekNonceRef.current) return;
    lastSeekNonceRef.current = seekRequest.nonce;
    const audio = audioRef.current;
    if (!audio) return;
    // Same clamp as App.handleSeek: just short of the session end, so the
    // seek never trips the timeupdate limit reset below instead of seeking.
    const t = Math.max(0, Math.min(SESSION_DURATION_SEC - 0.01, seekRequest.timeSec));
    try { audio.currentTime = t; } catch (e) { debugLog('[RecordButton] seek: currentTime set skipped', e); }
    if (onPlaybackFrame) {
      try { onPlaybackFrame(t / FRAME_HOP_SEC); } catch (e) { debugLog('[RecordButton] seek: onPlaybackFrame error', e); }
    }
    try { if (onSyncTime) onSyncTime(t); } catch (e) { debugLog('[RecordButton] seek: onSyncTime error', e); }
    try { if (onForceNeedleReset) onForceNeedleReset(t / SESSION_DURATION_SEC); } catch (e) { debugLog('[RecordButton] seek: onForceNeedleReset error', e); }
    debugLog('[RecordButton] seek applied', { timeSec: t });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [seekRequest]);

  // Track play/pause/ended on the audio element so the plain-language status
  // line under the controls can say what the app is doing right now.
  useEffect(() => {
    const audio = audioRef.current;
    if (!audio) return;
    const onPlayEvt = () => { setPlaying(true); setEnded(false); };
    const onPauseEvt = () => { setPlaying(false); };
    const onEndedEvt = () => { setPlaying(false); setEnded(true); };
    audio.addEventListener('play', onPlayEvt);
    audio.addEventListener('pause', onPauseEvt);
    audio.addEventListener('ended', onEndedEvt);
    return () => {
      audio.removeEventListener('play', onPlayEvt);
      audio.removeEventListener('pause', onPauseEvt);
      audio.removeEventListener('ended', onEndedEvt);
    };
  }, []);

  const handlePlay = async () => {
    if (!audioRef.current) {
      debugLog('[RecordButton] handlePlay: audioRef missing');
      return;
    }
    if (!playbackUrl) {
      debugLog('[RecordButton] handlePlay: no playbackUrl');
      return;
    }
    try {
      debugLog('[RecordButton] handlePlay: starting play', { srcBefore: audioRef.current.src, playbackUrl });
      try { if (onPlay) onPlay(); } catch (e) { debugLog('[RecordButton] onPlay error', e); } // clear stale pitch points from a previous pass
      // Every replay must re-send all hops from the top, otherwise they're
      // already in sentHopsRef from the previous pass and sendFrame never
      // fires again — leaving the just-cleared pitch panel empty forever.
      sentHopsRef.current = new Set();
      lastSentHopRef.current = -1;

      audioRef.current.src = playbackUrl;
      audioRef.current.load(); // resets cursor to zero

      debugLog('[RecordButton] handlePlay: after load', { readyState: audioRef.current.readyState, duration: audioRef.current.duration });
      // load() already resets currentTime to 0 per spec; guard this in case
      // readyState hasn't settled yet (can throw InvalidStateError in some browsers/timings)
      try { audioRef.current.currentTime = 0; } catch (e) { debugLog('[RecordButton] handlePlay: currentTime reset skipped', e); }
  try { if (onSyncTime) onSyncTime(0); } catch (e) { debugLog('[RecordButton] onSyncTime(start) error', e); }
      const playPromise = audioRef.current.play();
      if (playPromise && typeof playPromise.then === 'function') {
        await playPromise;
      }
      debugLog('[RecordButton] handlePlay: play started', { paused: audioRef.current.paused, currentTime: audioRef.current.currentTime });
    } catch (err) {
  debugLog('[RecordButton] handlePlay: play failed', err);
    }
  };

  // --- File load / decode helpers ---
  async function resampleToTarget(sampleBuffer: AudioBuffer, targetSampleRate: number) {
    if (sampleBuffer.sampleRate === targetSampleRate) return sampleBuffer;
    const numberOfChannels = sampleBuffer.numberOfChannels;
    const lengthInSec = sampleBuffer.duration;
    const offlineCtx = new OfflineAudioContext(numberOfChannels, Math.ceil(lengthInSec * targetSampleRate), targetSampleRate);
    const src = offlineCtx.createBufferSource();
    src.buffer = sampleBuffer;
    src.connect(offlineCtx.destination);
    src.start(0);
    const rendered = await offlineCtx.startRendering();
    return rendered;
  }

  async function decodeFileToMonoFloat32(arrayBuffer: ArrayBuffer) {
    const ac = new (window.AudioContext || (window as any).webkitAudioContext)();
    const decoded = await ac.decodeAudioData(arrayBuffer.slice(0));
    const resampled = await resampleToTarget(decoded, SAMPLE_RATE);
    try {
      // nothing
    } finally {
      try { ac.close(); } catch (e) { /* ignore */ }
    }
    // mixdown to mono
    const ch = resampled.numberOfChannels;
    const len = resampled.length;
    const out = new Float32Array(len);
    for (let c = 0; c < ch; c++) {
      const data = resampled.getChannelData(c);
      for (let i = 0; i < len; i++) out[i] = (out[i] || 0) + data[i] / ch;
    }
    return out;
  }

  const fileInputRef = useRef<HTMLInputElement | null>(null);
  const [loadedFileName, setLoadedFileName] = useState<string | null>(null);
  const [sendDuringPlayback, setSendDuringPlayback] = useState<boolean>(true);
  // Which analysis hops (see config/processingConfig.ts) have already been sent for the
  // currently loaded waveform, so we don't resend the same window twice.
  const sentHopsRef = useRef<Set<number>>(new Set());
  const lastSentHopRef = useRef<number>(-1);

  const handleLoadClick = () => fileInputRef.current?.click();

  const handleFileSelected = async (e: React.ChangeEvent<HTMLInputElement>) => {
    const f = e.target.files && e.target.files[0];
    if (!f) return;
    setLoadedFileName(f.name);
    try {
      const ab = await f.arrayBuffer();
      const mono = await decodeFileToMonoFloat32(ab);
      // set waveform and create playback blob
      setWaveformFull(mono);
      if (setWaveform) setWaveform(mono);
      const wavData = encodeWav(mono, SAMPLE_RATE);
      const wavCopy = wavData.slice();
      const blob = new Blob([wavCopy], { type: 'audio/wav' });
      const url = URL.createObjectURL(blob);
      setPlaybackUrl(url);
      debugLog('[RecordButton] handleFileSelected: loaded', f.name, 'samples', mono.length);
      // reset sent hops for this newly-loaded waveform
      sentHopsRef.current = new Set();
      lastSentHopRef.current = -1;
    } catch (err) {
      debugLog('[RecordButton] handleFileSelected: decode failed', err);
    }
  };

  // Sends the FRAME_WINDOW_SAMPLES-long analysis window starting at hopIndex * FRAME_HOP_SAMPLES.
  // Consecutive windows overlap (hop < window, see config/processingConfig.ts), and each one produces
  // one point in the pitch display at time = hopIndex * FRAME_HOP_SEC.
  async function sendFrame(hopIndex: number) {
    if (!waveformFull) return;
    const start = Math.floor(hopIndex * FRAME_HOP_SAMPLES);
    const end = Math.min(start + FRAME_WINDOW_SAMPLES, waveformFull.length);
    if (start >= end) return;
    const samples = waveformFull.subarray(start, end);
    const wavData = encodeWav(samples, SAMPLE_RATE);
    // Safe chunked conversion to base64 to avoid call-stack limits
    function uint8ToBase64(u8: Uint8Array) {
      const CHUNK = 0x8000; // 32k
      let i = 0;
      const parts: string[] = [];
      while (i < u8.length) {
        const slice = u8.subarray(i, i + CHUNK);
        parts.push(String.fromCharCode.apply(null, Array.from(slice)));
        i += CHUNK;
      }
      return btoa(parts.join(''));
    }
    const base64 = uint8ToBase64(wavData);
    const frameId = `file_frame_${hopIndex}`;
    const timeSec = hopIndex * FRAME_HOP_SEC;
    try {
  traceEvent({ kind: 'post_frame_start', hopIndex, timeSec });
  if (registerRequest) registerRequest(frameId, timeSec); // register in the frame registry before it leaves
  const res = await fetch('/api/analyze_frame', {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ frame_id: frameId, data: base64, filetype: 'audio/wav' })
      });
  const json = await res.json().catch(() => null);
  traceEvent({ kind: 'post_frame_result', hopIndex, timeSec, status: res.status, json });
  debugLog('[RecordButton] sendFrame: sent', hopIndex, 'resp', json || res.status);

  if (!resolveRequest) return;
  // The response IS the OQ's output for this frame (backend-java
  // OutputEnvelope): { frame_id, result: FrameAnalysisResult, dummy }.
  // A dummy output is the OQ declaring the frame lost — the only such
  // declaration there is (RF-07). Anything else that went wrong leaves the
  // frame pending in the registry; the frontend never closes it itself
  // (RF-11) and never substitutes a value for it.
  if (json && (json.dummy === true || (json.result && json.result.dummy === true))) {
    // The Vigilante's mark rides on the dummy's own result (backend-java
    // AnalysisResult.apDead): present only when the backend's Vigilante
    // had already declared the AP dead when this dummy was emitted.
    resolveRequest(frameId, { kind: 'dummy', apDead: !!(json.result && json.result.apDead === true) });
  } else if (!res.ok || !json || json.error || !json.result) {
    resolveRequest(frameId, { kind: 'error', httpStatus: res.status });
  } else {
    const result: FrameAnalysisResult = json.result;
    const pitchHz = (typeof result.pitchHz === 'number' && isFinite(result.pitchHz) && result.pitchHz > 0)
      ? result.pitchHz
      : null;
    const harmonicEnergy = (typeof result.harmonicEnergy === 'number' && isFinite(result.harmonicEnergy))
      ? result.harmonicEnergy
      : undefined;
    // Per-method point sets (fourth batch, req. 3): each method's value is
    // read ONLY from its own result field — one method's estimate is never
    // derived from another's. Legacy bridge: when the result carries NO
    // per-method field at all (both current backends: a single merged
    // pitchHz), that pitchHz IS the house estimator ACF-AMDF-HE (AA), so
    // it feeds the AA set — the number is the backend's real measurement
    // for this frame, only named for what it is. The bridge applies per
    // frame and disappears on its own once a result carries any per-method
    // field. See the loop report for the backend dependency.
    const methodHz = (v: number | null | undefined) =>
      (typeof v === 'number' && isFinite(v) && v > 0) ? v : undefined;
    const hasMethodFields = result.pitchPeakHz != null || result.pitchYinHz != null || result.pitchAaHz != null;
    const series = {
      peak: methodHz(result.pitchPeakHz),
      yin: methodHz(result.pitchYinHz),
      aa: methodHz(result.pitchAaHz) ?? (!hasMethodFields && pitchHz !== null ? pitchHz : undefined),
    };
    resolveRequest(frameId, { kind: 'data', pitchHz, harmonicEnergy, series });
  }
    } catch (e) {
  traceEvent({ kind: 'post_frame_error', hopIndex, timeSec, error: String(e) });
  debugLog('[RecordButton] sendFrame: error', e);
  if (resolveRequest) resolveRequest(frameId, { kind: 'error' }); // network-level failure: frame stays pending, API marked unavailable
    }
  }

  // Watch playback current time and send one overlapping analysis window per hop
  // (FRAME_HOP_SEC apart — see config/processingConfig.ts), so the pitch display gets a
  // point every hop instead of once per second.
  useEffect(() => {
    const audio = audioRef.current;
    if (!audio) return;
    const onTime = () => {
      if (!sendDuringPlayback || !waveformFull) return;
      const hopIndex = Math.floor(audio.currentTime / FRAME_HOP_SEC);
      // Catch up on any hops skipped between two timeupdate ticks (timeupdate
      // fires irregularly and may jump past more than one hop at a time).
      for (let i = lastSentHopRef.current + 1; i <= hopIndex; i++) {
        if (i >= 0 && !sentHopsRef.current.has(i)) {
          sentHopsRef.current.add(i);
          void sendFrame(i);
        }
      }
      if (hopIndex > lastSentHopRef.current) lastSentHopRef.current = hopIndex;
    };
    audio.addEventListener('timeupdate', onTime);
    return () => audio.removeEventListener('timeupdate', onTime);
  }, [sendDuringPlayback, waveformFull]);

  // While the Vigilante's mark stands, the status line says so in plain
  // language — one line, the only channel (RF-32) — ahead of the usual
  // playing/ended lines: the analysis has stopped, and what is missing
  // stays gray (the drawing itself does not change).
  const statusText = recording
    ? strings.recordButton.statusRecording
    : apDead
      ? strings.recordButton.statusApDead
    : playing
      ? syncLight === 'waiting'
        ? strings.recordButton.statusWaiting
        : strings.recordButton.statusPlaying
      : ended
        ? hasGaps
          ? strings.recordButton.statusDoneWithGaps
          : strings.recordButton.statusDone
        : playbackUrl
          ? loadedFileName
            ? strings.recordButton.statusLoadedFile.replace('{name}', loadedFileName)
            : strings.recordButton.statusLoaded
          : strings.recordButton.statusReady;

  // The single status light (Carlos, 2026-12-29), sitting in the status line
  // — the only message channel (RF-32). It never blinks or animates (RF-20);
  // its meaning is also its accessible label.
  const lightColor = syncLight === 'insync'
    ? colors.statusInSync
    : syncLight === 'waiting'
      ? colors.statusWaiting
      : syncLight === 'noapi' || syncLight === 'apdead'
        ? colors.statusNoApi
        : colors.blue[500];
  const lightLabel = syncLight === 'insync'
    ? strings.recordButton.syncInSync
    : syncLight === 'waiting'
      ? strings.recordButton.syncWaiting
      : syncLight === 'noapi'
        ? strings.recordButton.syncNoApi
        : syncLight === 'apdead'
          ? strings.recordButton.syncApDead
          : strings.recordButton.syncApiAvailable;

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
      <div style={{ display: 'flex', alignItems: 'center', gap: 12, flexWrap: 'wrap' }}>
        <button
          style={{
            height: 44,
            padding: '10px 24px',
            fontSize: 16,
            fontWeight: 500,
            background: recording ? colors.buttonActiveBg : colors.buttonPrimaryBg,
            color: colors.buttonPrimaryText,
            border: 'none',
            borderRadius: 8,
            cursor: 'pointer',
            transition: 'background 0.2s',
          }}
          onClick={handleClick}
        >
          {recording ? strings.recordButton.stop : strings.recordButton.record}
        </button>
        <button
          style={{
            height: 44,
            padding: '10px 24px',
            fontSize: 16,
            fontWeight: 500,
            background: playbackUrl ? colors.buttonSecondaryBg : colors.gray[200],
            color: playbackUrl ? colors.buttonPrimaryText : colors.gray[500],
            border: 'none',
            borderRadius: 8,
            cursor: playbackUrl ? 'pointer' : 'not-allowed',
          }}
          onClick={handlePlay}
          disabled={!playbackUrl}
        >
          {strings.recordButton.play}
        </button>
        <input ref={fileInputRef} type="file" accept="audio/*" style={{ display: 'none' }} onChange={handleFileSelected} />
        <button
          style={{ height: 44, padding: '10px 24px', fontSize: 16, fontWeight: 500, background: colors.gray[100], color: colors.bodyText, border: '1px solid ' + colors.border, borderRadius: 8, cursor: 'pointer' }}
          onClick={handleLoadClick}
        >
          {strings.recordButton.loadFile}
        </button>
        <audio ref={audioRef} src={playbackUrl || undefined} autoPlay={false} style={{ display: showControls ? 'block' : 'none' }} controls={showControls} />
      </div>
      <div aria-live="polite" style={{ fontSize: 13, color: colors.mutedText, display: 'flex', alignItems: 'center', gap: 8 }}>
        <span
          role="img"
          aria-label={lightLabel}
          title={lightLabel}
          style={{ width: 10, height: 10, borderRadius: '50%', background: lightColor, flex: '0 0 auto', display: 'inline-block' }}
        />
        <span>{statusText}</span>
      </div>
      <div style={{ display: 'flex', gap: 16, alignItems: 'center', flexWrap: 'wrap' }}>
        <label style={{ color: colors.mutedText, fontSize: 13, display: 'inline-flex', alignItems: 'center', minHeight: 32 }}>
          <input type="checkbox" style={{ accentColor: colors.blue[500] }} checked={showControls} onChange={e => setShowControls(e.target.checked)} /> {strings.recordButton.showAudioControls}
        </label>
        <label style={{ color: colors.mutedText, fontSize: 13, display: 'inline-flex', alignItems: 'center', minHeight: 32 }}>
          <input type="checkbox" style={{ accentColor: colors.blue[500] }} checked={sendDuringPlayback} onChange={e => setSendDuringPlayback(e.target.checked)} /> {strings.recordButton.sendFramesDuringPlayback}
        </label>
      </div>
  {/* Panels moved to App.tsx to avoid duplicated UI; RecordButton exposes waveform/pitch via props */}
    </div>
  );
};

export default RecordButton;
