// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

package frigg.backend;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The output/drawer synchronization (Carlos, 2026-12-29): a frame that
 * leaves the OQ waits for the drawer, and the drawer waits for the frame.
 */
class DrawerSyncTest {

    private static OutputEnvelope envelope(int seq) {
        return new OutputEnvelope("file_frame_" + seq, seq,
                new AnalysisResult(440.0, 0.3, 0.5, true, null, false), false);
    }

    @Test
    void drawerWaitsForTheFrameWhenItArrivesFirst() throws InterruptedException {
        DrawerSync sync = new DrawerSync();
        AtomicReference<OutputEnvelope> taken = new AtomicReference<>();
        CountDownLatch drawerDone = new CountDownLatch(1);
        Thread drawer = new Thread(() -> {
            try {
                taken.set(sync.awaitFrame(0, 5000));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                drawerDone.countDown();
            }
        });
        drawer.start();

        // The drawer is waiting; nothing has come out yet.
        assertFalse(drawerDone.await(200, TimeUnit.MILLISECONDS));
        assertNull(sync.awaitFrame(9, 100)); // a frame that never comes out times out

        sync.offer(envelope(0)); // the frame leaves the OQ and meets the drawer
        assertTrue(drawerDone.await(3000, TimeUnit.MILLISECONDS));
        assertNotNull(taken.get());
        assertEquals(0, taken.get().seq());
        assertTrue(sync.isCollected(0));
    }

    @Test
    void frameWaitsForTheDrawerWhenItComesOutFirst() throws InterruptedException {
        DrawerSync sync = new DrawerSync();
        sync.offer(envelope(3));

        // The frame is out and waiting for the drawer.
        assertTrue(sync.isWaitingForDrawer(3));
        assertEquals(1, sync.waitingCount());
        assertFalse(sync.awaitCollected(3, 150),
                "the output side must still be waiting: nobody collected the frame");

        OutputEnvelope taken = sync.awaitFrame(3, 1000); // the drawer arrives
        assertNotNull(taken);
        assertFalse(sync.isWaitingForDrawer(3));
        assertTrue(sync.awaitCollected(3, 1000));
        assertEquals(0, sync.waitingCount());
    }

    @Test
    void forgetBelowReleasesCollectedOutputsButNeverUncollectedOnes()
            throws InterruptedException {
        DrawerSync sync = new DrawerSync();
        for (int seq = 0; seq < 6; seq++) {
            sync.offer(envelope(seq));
        }
        // The drawer collects 0..4; 5 stays waiting for the drawer.
        for (int seq = 0; seq < 5; seq++) {
            assertNotNull(sync.awaitFrame(seq, 1000));
        }
        sync.forgetBelow(5);

        assertEquals(1, sync.offeredCount(),
                "only the uncollected output survives retention");
        assertTrue(sync.isWaitingForDrawer(5),
                "an output still waiting for the drawer is never forgotten");
        assertNotNull(sync.awaitFrame(5, 1000),
                "the waiting output can still be collected after retention");
        // A collected-and-forgotten frame is gone for good: asking again
        // returns at once instead of waiting for something that will never
        // be offered again.
        long start = System.currentTimeMillis();
        assertNull(sync.awaitFrame(2, 5000));
        assertTrue(System.currentTimeMillis() - start < 1000,
                "a forgotten frame must not keep the drawer waiting");
    }
}
