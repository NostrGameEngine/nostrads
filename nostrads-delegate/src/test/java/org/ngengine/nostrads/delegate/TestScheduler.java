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
    public void rejectBadLimits() {
        assertThrows(Exception.class, () -> Settings.from(Map.of("maxConcurrentNegotiationsPerViewer", 0)));
        assertThrows(Exception.class, () -> Settings.from(Map.of("maxCreatives", -1)));
        assertThrows(
            Exception.class,
            () -> Settings.from(Map.of("maxCampaignsPerAdvertiser", 8, "maxCreativesPerAdvertiser", 1))
        );
    }
}
