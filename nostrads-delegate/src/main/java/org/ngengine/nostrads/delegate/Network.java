/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.delegate;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.ngengine.nostr4j.*;
import org.ngengine.nostr4j.event.SignedNostrEvent;
import org.ngengine.nostrads.security.VerifiedNostrPool;
import org.ngengine.platform.AsyncTask;

public final class Network {

    private Network() {}

    public static <T> T waitFor(AsyncTask<T> task, int seconds) throws Exception {
        CompletableFuture<T> result = new CompletableFuture<>();
        task.observeCompletion(result::complete, result::completeExceptionally);
        return result.get(seconds, TimeUnit.SECONDS);
    }

    /** Never count another relay's EOSE, including a local cache, as completion of a network page. */
    public static List<SignedNostrEvent> page(VerifiedNostrPool pool, String relay, NostrFilter filter, int limit, int seconds)
        throws Exception {
        NostrSubscription sub = pool.subscribe(filter.clone().limit(limit), List.of(relay));
        Map<String, SignedNostrEvent> events = new LinkedHashMap<>();
        CountDownLatch done = new CountDownLatch(1);
        sub
            .addEventListener((s, e, stored) -> {
                synchronized (events) {
                    if (events.size() < limit && filter.matches(e)) events.put(e.getId(), e);
                    if (events.size() >= limit) done.countDown();
                }
            })
            .addEoseListener((s, r, all) -> {
                if (r != null && relay.equals(r.getUrl())) done.countDown();
            });
        try {
            sub.open();
            if (!done.await(seconds, TimeUnit.SECONDS)) throw new TimeoutException("Incomplete relay page");
            synchronized (events) {
                return List.copyOf(events.values());
            }
        } finally {
            sub.close();
        }
    }
}
