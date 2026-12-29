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
  appSubtitle: 'El pitch es la altura de un sonido. Graba tu voz o una nota y míralo al reproducir.',

  waveformPanel: {
    heading: 'Forma de onda',
    groupLabel: 'Vista:',
    modeWaveform: 'Forma de onda',
    modeSpectrogram: 'Espectrograma',
    emptyNotice: 'Sin audio todavía',
  },

  pitchPanel: {
    heading: 'Pitch',
    groupLabel: 'Método:',
    modePeak: 'Pico espectral',
    modeYin: 'YIN',
    modeOwn: 'ACF-AMDF-HE',
    emptyNotice: 'El contorno de pitch aparecerá al reproducir',
    canvasLabel: 'Contorno de pitch: frecuencia en hercios frente a tiempo, de 0 a 6 segundos. La aguja se puede mover pulsando o arrastrando sobre el gráfico.',
  },

  recordButton: {
    record: 'Grabar',
    stop: 'Detener',
    play: 'Reproducir',
    loadFile: 'Cargar archivo',
    showAudioControls: 'Mostrar controles de audio',
    sendFramesDuringPlayback: 'Analizar mientras se reproduce',
    loadedFilePrefix: 'Cargado: ',
    openInNewTab: 'Abrir en una pestaña nueva',
    testPlay: 'Probar reproducción (Audio nuevo)',
    // Plain-language status line shown under the transport controls.
    statusReady: 'Listo. Graba 6 segundos o carga un archivo de audio.',
    statusRecording: 'Grabando… habla, canta o toca ahora.',
    statusLoaded: 'Audio listo. Pulsa Reproducir para ver su pitch.',
    statusLoadedFile: 'Audio listo: {name}. Pulsa Reproducir para ver su pitch.',
    statusPlaying: 'Reproduciendo y analizando…',
    statusWaiting: 'Esperando datos…',
    statusDone: 'Reproducción terminada.',
    // Plain language, no error tone, no frame counts or pipeline jargon (RF-09).
    statusDoneWithGaps: 'Reproducción terminada. Faltan algunos datos en este tramo.',
    // The Vigilante's mark has latched (Carlos, 2026-12-29): the backend
    // declared the AP dead. Plain language, one line, no jargon (RF-09).
    statusApDead: 'El análisis se ha detenido. Los tramos sin datos quedan en gris.',
    // Accessible labels for the single status light (Carlos, 2026-12-29).
    syncInSync: 'Todo actualizado',
    syncWaiting: 'Esperando datos',
    syncApiAvailable: 'Servicio de análisis disponible',
    syncNoApi: 'Sin conexión con el servicio de análisis',
    syncApDead: 'Análisis detenido',
  },

  configPanel: {
    collapseToggle: '›', // chevron shown before "heading" in the clickable header (rotates when open)
    heading: 'Configuración',
    emptyNotice: 'Nada que ajustar por ahora.',
  },

  debugLog: {
    heading: 'Registro de depuración',
  },
};
