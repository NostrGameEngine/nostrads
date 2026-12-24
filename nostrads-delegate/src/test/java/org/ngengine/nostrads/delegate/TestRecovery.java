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
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.ngengine.nostr4j.NostrFilter;
import org.ngengine.nostr4j.event.*;
import org.ngengine.nostr4j.signer.NostrKeyPairSigner;

public class TestRecovery {

    @Test
    public void noGlobalHistoryCeilingOrFalseCheckpoint() throws Exception {
        SignedNostrEvent event = NostrKeyPairSigner
            .generate()
            .sign(new UnsignedNostrEvent().withKind(30100).withContent("fixture"))
            .await();
        AtomicInteger processed = new AtomicInteger();
        // One row per inclusive second. The fixture only exercises pagination, not signature validation.
        Recovery.Source source = (filter, limit) ->
            Collections.nCopies(
                Math.min(limit, Math.toIntExact(filter.getUntil().getEpochSecond() - filter.getSince().getEpochSecond() + 1)),
                event
            );
        NostrFilter filter = new NostrFilter().withKind(30100);
        assertTrue(Recovery.pages(source, filter, 100, 20300, e -> processed.incrementAndGet()));
        assertEquals(20201, processed.get());
        assertFalse(Recovery.pages((f, n) -> Collections.nCopies(n, event), filter, 10, 10, e -> fail()));
        NostrFilter authors = new NostrFilter().withKind(30100).withAuthor("1".repeat(64)).withAuthor("2".repeat(64));
        processed.set(0);
        assertTrue(
            Recovery.pages(
                (f, n) -> Collections.nCopies(f.getAuthors().size() * 128, event),
                authors,
                10,
                10,
                e -> processed.incrementAndGet()
            )
        );
        assertEquals(256, processed.get());
    }

    @Test
    public void cacheMissIsNotATimeout() throws Exception {
        LookupCache<String> cache = new LookupCache<>(1, 900);
        assertThrows(
            java.util.concurrent.TimeoutException.class,
            () ->
                cache.get(
                    "a",
                    () -> {
                        throw new java.util.concurrent.TimeoutException();
                    }
                )
        );
        assertNull(cache.get("a", () -> null));
        assertNull(cache.get("a", () -> "not yet"));
        cache.invalidate("a");
        assertEquals("new", cache.get("a", () -> "new"));
        cache.get("b", () -> "another");
        assertEquals("fresh", cache.get("a", () -> "fresh"));
    }
}
