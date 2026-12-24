/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.delegate;

import static org.junit.Assert.*;

import java.util.*;
import java.util.concurrent.*;
import org.junit.Test;

public class TestScheduler {

    @Test
    public void fairAndBounded() throws Exception {
        Settings settings = Settings.from(Map.of("maxConcurrentNegotiations", 5));
        CountDownLatch running = new CountDownLatch(4), release = new CountDownLatch(1), complete = new CountDownLatch(
            20
        ), other = new CountDownLatch(1);
        try (FairScheduler scheduler = new FairScheduler(settings)) {
            for (int i = 0; i < 20; i++) assertTrue(
                scheduler.submit(
                    "a" + i,
                    "a",
                    "bid",
                    () -> {
                        running.countDown();
                        try {
                            release.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        complete.countDown();
                    },
                    () -> {}
                )
            );
            assertTrue(running.await(1, TimeUnit.SECONDS));
            assertEquals(4, scheduler.active());
            assertEquals(16, scheduler.queued());
            scheduler.submit("other", "b", "bid", other::countDown, () -> {});
            assertTrue(other.await(1, TimeUnit.SECONDS));
            release.countDown();
            assertTrue(complete.await(1, TimeUnit.SECONDS));
        }
    }

    @Test
    public void deadlinesDoNotNeedAFreeWorker() throws Exception {
        long[] clock = { 0 };
        Settings settings = Settings.from(Map.of("maxConcurrentNegotiations", 1, "maxQueuedNegotiations", 1));
        CountDownLatch start = new CountDownLatch(1), release = new CountDownLatch(1), refused = new CountDownLatch(1);
        try (FairScheduler scheduler = new FairScheduler(settings, () -> clock[0])) {
            try {
                scheduler.submit(
                    "first",
                    "a",
                    "b",
                    () -> {
                        start.countDown();
                        try {
                            release.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    },
                    () -> {}
                );
                assertTrue(start.await(2, TimeUnit.SECONDS));
                assertTrue(scheduler.submit("second", "a", "b", () -> fail("expired"), refused::countDown));
                assertFalse(scheduler.submit("third", "a", "b", () -> {}, () -> {}));
                clock[0] = TimeUnit.SECONDS.toNanos(3);
                scheduler.expire();
                assertEquals(0, refused.getCount());
                assertEquals(0, scheduler.queued());
                assertEquals(1, scheduler.active());
                assertEquals(1, scheduler.timedOut.sum());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    public void rejectBadLimits() {
        assertThrows(Exception.class, () -> Settings.from(Map.of("maxConcurrentNegotiationsPerViewer", 0)));
        assertThrows(Exception.class, () -> Settings.from(Map.of("maxCreatives", -1)));
        assertThrows(
            Exception.class,
            () -> Settings.from(Map.of("maxCampaignsPerAdvertiser", 8, "maxCreativesPerAdvertiser", 1))
        );
    }
}
