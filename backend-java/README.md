# frigg-f0 — Java backend

Copyright (C) 2026 Carlos de Obaldia Pastor — AGPL-3.0-or-later

The Java 21 backend for frigg-f0. It serves the same HTTP contract the
frontend already uses against the Python reference backend (`backend/`):

```
POST /api/analyze_frame  {"frame_id": "file_frame_0", "data": "<base64 WAV>", "filetype": "audio/wav"}
-> 200 {"frame_id": "file_frame_0", "result": {"pitchHz": ..., "energy": ..., "harmonicEnergy": ..., "detected": ..., "series": {...}}}
```

Every result also carries `"series"`: the three pitch point sets the
frontend history shows (Carlos's frontend requirements, fourth round,
2026-12-29). Each set is `{"pitchHz": number|null, "detected": boolean}`:

- `"aa"` — ACF-AMDF-HE (AA for short), the house estimator chain
  (autocorrelation, zero-crossing fallback). The top-level
  `pitchHz`/`detected` are this set, unchanged.
- `"yin"` — YIN (difference function + cumulative mean normalized
  difference), implemented in pure Java; the Python reference only has
  YIN inside aubio.
- `"spectralPeaks"` — the strongest peak of the window's magnitude
  spectrum; no counterpart exists in the Python reference.

The frontend radio buttons `'peak' | 'yin' | 'rnd'` map to
`spectralPeaks | yin | aa`. Dummy and error results carry the series
block with all three sets null, so the shape never changes.

The same three sets also travel as flat fields at the top level of the
result — `"pitchAaHz"`, `"pitchYinHz"`, `"pitchPeakHz"`, each
`number|null` — because the frontend reads exactly those names; both
shapes are served, and an absent flat field would mean "not served".

Errors mirror the Python backend: 400 for missing/invalid input, 413 for
oversize payloads. The Python backend remains in the repo as the behavioral
reference; this backend reimplements it in Java with the AFB/OQ pipeline
described below.

## The pipeline (specification by Carlos, 2026-12-29)

Every frame travels: **SequenceTracker → AFB → processor → OQ → output**.

- **SequenceTracker** — each frame gets a sequence number (parsed from the
  trailing integer of its `frame_id`) plus arrival metadata, so any frame
  can be located: whether it arrived, what precedes/follows it, and which
  sequence numbers are missing (gaps).
- **AFB (Analysis Frame Buffer)** — a FIFO queue. Frames are processed one
  by one, in their true order. A frame whose OQ slot has already resolved
  as dummy — its fate is definitive and its late discard is governed by
  its WARTER — is drained from the buffer instead of occupying it for the
  rest of the session (Carlos's rule, 2026-12-29), so under a sustained
  analyzer death the buffer holds only frames whose fate is still open.
- **Arrival signal** — opens when a frame arrives and has not been
  processed yet; closes when processing finishes. The OQ subscribes to it.
- **OQ (Output Queue)** — receives the arrival signal (the frame now waits
  for output) and starts a timer per frame. Outputs leave strictly in
  sequence order. If a frame's result does not arrive within
  `OQ_FRAME_TIMEOUT_SECONDS`, the OQ emits a **dummy** output (marked
  `"dummy": true` in the result) and launches a **WARTER**.
- **WARTER** — waits for one late frame. When it arrives, the WARTER logs
  how long it was delayed and what the frame wanted to say (the content of
  its result), discards it, and disintegrates. The delay is measured and
  the discarded information is kept in the log (Carlos's decision,
  2026-12-29). If the WARTER
  pool exceeds `WARTER_POOL_MAX`, all WARTERs disintegrate and the event is
  logged — including the new WARTER that triggered the overflow, which
  does not enter the emptied pool; no WARTER survives an overflow
  (Carlos's decision, 2026-12-29).
- **Vigilante** — the supervisor that watches the AP (the Audio
  Processor: the component that reviews a frame and returns the pitch).
  If the AP returns no result for longer than `VIGILANTE_TIMEOUT_SECONDS`
  while work is in progress or pending, the Vigilante declares the AP
  dead — once, in this backend's log, naming the frame it died on (until
  then that frame reads as a plain `TIMED_OUT`). From the declaration on,
  every dummy the OQ emits carries the mark `"apDead": true` in its
  result, in the same response — no new channel. A merely slow AP is
  never declared and never marked: its late frames stay governed by the
  WARTER delay rule (Carlos's decision, 2026-12-29).
- **Processor context** — while processing, a processor knows its present
  frame, whether the future block (next frame) has arrived, and can access
  any frame up to **NFP** frames into the past. The context is a snapshot
  taken when processing starts.
- **Retention is the NFP window** — the backend's memory of the past is
  exactly NFP frames: OQ slots, emitted envelopes, drawer records and
  tracker records older than that window behind the progress are freed
  (Carlos's decision, 2026-12-29). An output still waiting for the drawer
  is never freed by retention.
- **Events live only in this backend's log** — there is no event channel
  to the frontend (Carlos's decision, 2026-12-29). At shutdown the OQ
  delivers every pending event to the log: slots still waiting get their
  closing line and each WARTER writes its final line before shutdown
  returns.
- **Packaging** — frames are packed in the clear, with **no encryption and
  no quantization**: the bytes travel through the AFB, the processor and
  the OQ exactly as the frame came out.
- **Output/drawer synchronization** — part of the OQ's output contract:
  when a frame comes out of the OQ it waits, because the drawer (the
  component that draws in the frontend) is also waiting. The frame that
  leaves waits for the drawer; the drawer waits for the frame. They meet
  in the OQ's `DrawerSync` rendezvous: an emitted output is "waiting for
  the drawer" until the drawer collects it (frame state `EMITTED` →
  `DRAWN`). In the HTTP server, the request handler is the drawer's agent:
  it waits for the frame's output and collects it, and the response
  carries the frame to the frontend's drawer.

## Configuration (environment variables)

Names and defaults mirror the Python backend's config files.

| Variable | Default | Meaning |
|---|---|---|
| `FLASK_PORT` | `8080` | HTTP port |
| `MAX_AUDIO_SIZE_MB` | `10` | Maximum audio payload |
| `ENERGY_THRESHOLD` | `0.02` | RMS energy required to attempt pitch detection |
| `MIN_PITCH_HZ` / `MAX_PITCH_HZ` | `80` / `1000` | Pitch range |
| `OQ_FRAME_TIMEOUT_SECONDS` | `2.0` | OQ timer per frame before a dummy goes out |
| `VIGILANTE_TIMEOUT_SECONDS` | `3 × OQ_FRAME_TIMEOUT_SECONDS` (`6.0` with defaults) | The Vigilante's silence threshold: no AP result for this long, with work in progress or pending, and the AP is declared dead in the log; dummies emitted afterwards carry `"apDead": true` |
| `WARTER_POOL_MAX` | `64` | WARTER pool size; overflow disintegrates the whole pool |
| `NFP_FRAMES_PAST` | `6` | Frames into the past a processor may look (set by Carlos, 2026-12-29) |
| `SIMULAR_ANALIZADOR_MUERTO` | `false` | Fault injection: the analyzer dies as if by SIGSEGV and never produces results again, while frames keep arriving (Carlos's scenario, 2026-12-29) |
| `SIMULAR_MUERTE_TRAS_FRAMES` | `0` | Fault-injection death point: frames analyzed normally before the analyzer dies (0 = dead from the first frame) |

## Build and run

Requires JDK 21 and Maven. No Docker. Zero runtime dependencies (HTTP via
the JDK's `com.sun.net.httpserver`, JSON via a minimal in-tree codec,
logging via `java.util.logging`); JUnit is test-scope only.

```bash
mvn test            # compile + the specification test suite
mvn package         # runnable jar in target/
java -jar target/frigg-backend-0.1.0.jar
```

The server listens on port 8080 and serves the frontend exactly like the
Python backend does.

## Notes on parity with the Python reference

- Pitch detection: the Python YIN path needs aubio; where aubio is absent
  the Python code falls back to autocorrelation + zero-crossing, which is
  what this backend ports, with the same ranges and thresholds.
- `harmonicEnergy` mirrors the Python reference's documented placeholder
  (0.5 when a pitch is detected, 0.0 otherwise) until a real measurement
  replaces it on both sides.
- 8-bit WAV samples are read as int8, as the Python decoder does.
