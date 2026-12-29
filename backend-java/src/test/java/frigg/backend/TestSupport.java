// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** Shared helpers for the specification tests. */
final class TestSupport {

    private TestSupport() {
    }

    static PipelineConfig config(double oqTimeoutSeconds, int warterPoolMax) {
        return new PipelineConfig(oqTimeoutSeconds, warterPoolMax, 6,
                0.02, 80, 1000, 0, 10);
    }

    /** Polls the condition every 10 ms until it holds or the deadline passes. */
    static boolean awaitTrue(Supplier<Boolean> condition, long timeoutMillis) {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.get()) {
                return true;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return condition.get();
    }

    /** Captures the log records of one class logger until closed. */
    static final class LogCapture extends Handler implements AutoCloseable {
        private final Logger logger;
        private final List<LogRecord> records = new CopyOnWriteArrayList<>();
        private final Level previousLevel;
        private final boolean previousUseParent;

        LogCapture(Class<?> type) {
            this.logger = Logger.getLogger(type.getName());
            this.previousLevel = logger.getLevel();
            this.previousUseParent = logger.getUseParentHandlers();
            logger.setLevel(Level.ALL);
            logger.setUseParentHandlers(false);
            setLevel(Level.ALL);
            logger.addHandler(this);
        }

        @Override
        public void publish(LogRecord record) {
            records.add(record);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
            logger.removeHandler(this);
            logger.setLevel(previousLevel);
            logger.setUseParentHandlers(previousUseParent);
        }

        boolean anyMessageContains(String fragment) {
            for (LogRecord record : records) {
                if (record.getMessage() != null && record.getMessage().contains(fragment)) {
                    return true;
                }
            }
            return false;
        }
    }
}
