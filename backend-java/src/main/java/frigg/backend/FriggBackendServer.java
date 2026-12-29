// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * HTTP entry point of the Java backend. It serves the same contract the
 * frontend already uses against the Python reference backend
 * (backend/app.py):
 *
 *   POST /api/analyze_frame  {"frame_id": "...", "data": "<base64 WAV>",
 *                             "filetype": "audio/wav"}
 *   -&gt; 200 {"frame_id": "...", "result": FrameAnalysisResult}
 *
 * with the same error semantics (400 missing/invalid input, 413 oversize).
 * Internally each request travels the AFB -&gt; processor -&gt; OQ pipeline
 * and the response is the OQ's output for that frame, which may be the
 * marked dummy payload if the frame timed out at the OQ. The handler is
 * the drawer's agent in the output synchronization (see DrawerSync): the
 * frame's output waits in the OQ's rendezvous while the handler waits for
 * it, and the handler collects it with OutputHandle.await() — the response
 * then carries the frame to the frontend's drawer.
 */
public final class FriggBackendServer {

    private static final Logger LOG = Logger.getLogger(FriggBackendServer.class.getName());

    private final PipelineConfig config;
    private final FramePipeline pipeline;
    private HttpServer server;

    public FriggBackendServer(PipelineConfig config, FramePipeline pipeline) {
        this.config = config;
        this.pipeline = pipeline;
    }

    public static FriggBackendServer create(PipelineConfig config) {
        FrameAnalyzer analyzer = new WavFrameAnalyzer(config);
        if (config.simulateDeadAnalyzer) {
            // Fault injection (Carlos's scenario, 2026-12-29): the analyzer
            // dies like a C executable killed by SIGSEGV and never answers
            // again, while frames keep arriving. Only when configured.
            analyzer = new DeadAnalyzerSimulation(analyzer,
                    config.analyzerDeathAfterFrames);
            LOG.warning("FAULT INJECTION ACTIVE (SIMULAR_ANALIZADOR_MUERTO): "
                    + "the analyzer will die after "
                    + config.analyzerDeathAfterFrames
                    + " analyzed frame(s) and produce no results ever again");
        }
        return new FriggBackendServer(config, new FramePipeline(config, analyzer));
    }

    public void start() throws IOException {
        pipeline.start();
        server = HttpServer.create(new InetSocketAddress(config.port), 0);
        server.createContext("/api/analyze_frame", this::handleAnalyzeFrame);
        server.setExecutor(Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "http-worker");
            thread.setDaemon(true);
            return thread;
        }));
        server.start();
        LOG.info("frigg Java backend listening on port " + actualPort());
    }

    public void stop() {
        if (server != null) {
            server.stop(0);
        }
        pipeline.stop();
    }

    /** The port the server is actually bound to (differs from the configured
     *  port when 0 was requested, e.g. in tests). */
    public int actualPort() {
        return (server != null) ? server.getAddress().getPort() : config.port;
    }

    public FramePipeline pipeline() {
        return pipeline;
    }

    private void handleAnalyzeFrame(HttpExchange exchange) throws IOException {
        LOG.info("POST /api/analyze_frame: request received");
        try {
            if (!"POST".equals(exchange.getRequestMethod())) {
                respond(exchange, 405, "{\"error\":\"Method not allowed\"}");
                return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8);
            Map<String, Object> payload;
            try {
                payload = MiniJson.parseObject(body);
            } catch (MiniJson.JsonException e) {
                respond(exchange, 400, "{\"error\":\"Invalid JSON body\"}");
                return;
            }
            String frameId = MiniJson.stringField(payload, "frame_id");
            String dataB64 = MiniJson.stringField(payload, "data");
            String filetype = MiniJson.stringField(payload, "filetype");
            if (filetype == null) {
                filetype = "audio/wav";
            }
            if (frameId == null || frameId.isEmpty() || dataB64 == null || dataB64.isEmpty()) {
                respond(exchange, 400, "{\"error\":\"Missing frame_id or data\"}");
                return;
            }

            long maxBytes = (long) config.maxAudioSizeMb * 1024 * 1024;
            if (dataB64.length() > maxBytes * 2) { // base64 overhead guard, as in app.py
                respond(exchange, 413, "{\"error\":\"Audio payload too large\"}");
                return;
            }
            byte[] audioBytes;
            try {
                audioBytes = Base64.getDecoder().decode(dataB64);
            } catch (IllegalArgumentException e) {
                respond(exchange, 400, "{\"error\":\"Invalid base64 audio data\"}");
                return;
            }
            if (audioBytes.length > maxBytes) {
                respond(exchange, 413, "{\"error\":\"Audio payload too large\"}");
                return;
            }

            FramePipeline.OutputHandle handle = pipeline.submit(frameId, audioBytes, filetype);
            // The OQ guarantees an output for every frame within its timeout
            // (the real result or the dummy), so this wait is short; the
            // extra margin is only a safety net.
            long waitMillis = Math.round(config.oqFrameTimeoutSeconds * 1000.0) + 10_000;
            OutputEnvelope output = handle.await(waitMillis);
            if (output == null) {
                LOG.severe("No OQ output for frame_id=" + frameId + " after "
                        + waitMillis + " ms");
                respond(exchange, 504, "{\"error\":\"Analysis timed out\"}");
                return;
            }
            respond(exchange, 200, "{\"frame_id\":" + MiniJson.quote(frameId)
                    + ",\"result\":" + output.result().toJson() + "}");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.log(Level.WARNING, "Request interrupted", e);
            respond(exchange, 500, "{\"error\":\"Request interrupted\"}");
        } catch (IllegalStateException e) {
            // E.g. the pipeline is stopped: a clear, immediate 503 instead
            // of a frame accepted into a pipeline nobody will drain.
            LOG.log(Level.WARNING, "Request rejected: " + e.getMessage());
            respond(exchange, 503, "{\"error\":" + MiniJson.quote(e.getMessage()) + "}");
        } catch (RuntimeException e) {
            LOG.log(Level.SEVERE, "Unhandled error in /api/analyze_frame", e);
            respond(exchange, 500, "{\"error\":\"Internal error\"}");
        }
    }

    private static void respond(HttpExchange exchange, int status, String json)
            throws IOException {
        LOG.info("POST /api/analyze_frame: response " + status);
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    public static void main(String[] args) throws IOException {
        PipelineConfig config = PipelineConfig.fromEnvironment();
        FriggBackendServer server = FriggBackendServer.create(config);
        Runtime.getRuntime().addShutdownHook(new Thread(server::stop, "shutdown"));
        server.start();
    }
}
