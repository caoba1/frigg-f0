// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

/**
 * Single source of truth for every piece of user-facing text in the frontend.
 * Centralized here so the whole app can be translated by editing this one file.
 *
 * This does not implement language switching — it's a single-language string
 * table. For config values (colors, sizes, timings) see uiConfig.ts; for
 * audio/DSP parameters see processingConfig.ts.
 */

export const strings = {
  // Used for both the <h1> heading (App.tsx) and the browser tab title
  // (kept in sync with index.html's static <title> at runtime).
  appTitle: 'Pitch Extraction Demo',
  // One calm line under the title saying what the app does, in plain words.
  appSubtitle: 'Reprodúcelo y observa su pitch',

  waveformPanel: {
    heading: 'Waveform',
    groupLabel: 'Vista:',
    modeWaveform: 'Waveform',
    modeSpectrogram: 'Spectrogram',
    emptyNotice: 'Sin audio todavía',
  },

  pitchPanel: {
    heading: 'Pitch',
    groupLabel: 'Método:',
    modePeak: 'Peak of Sp.',
    modeYin: 'YIN',
    modeOwn: 'OWN',
    emptyNotice: 'El contorno de pitch aparecerá al reproducir',
    canvasLabel: 'Contorno de pitch: frecuencia en hercios frente a tiempo, de 0 a 6 segundos',
  },

  recordButton: {
    record: 'Record',
    stop: 'Stop',
    play: 'Play',
    loadFile: 'Load file',
    showAudioControls: 'Mostrar controles de audio',
    sendFramesDuringPlayback: 'Analizar mientras se reproduce',
    loadedFilePrefix: 'Loaded: ',
    openInNewTab: 'Open in new tab',
    testPlay: 'Test Play (new Audio)',
    // Plain-language status line shown under the transport controls.
    statusReady: 'Listo. Graba 6 segundos o carga un archivo de audio.',
    statusRecording: 'Grabando… habla, canta o toca ahora.',
    statusLoaded: 'Audio listo. Pulsa Play para reproducirlo y ver su pitch.',
    statusPlaying: 'Reproduciendo y analizando…',
    statusDone: 'Reproducción terminada.',
  },

  configPanel: {
    collapseToggle: '›', // chevron shown before "heading" in the clickable header (rotates when open)
    heading: 'Configuration',
    emptyNotice: 'Nada que ajustar por ahora.',
  },

  debugLog: {
    heading: 'Debug log',
  },
};
