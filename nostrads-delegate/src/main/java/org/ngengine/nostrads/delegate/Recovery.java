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
import org.ngengine.nostr4j.*;
import org.ngengine.nostr4j.event.SignedNostrEvent;
import org.ngengine.nostrads.delegate.storage.sqlite.Bids;
import org.ngengine.nostrads.security.VerifiedNostrPool;

public final class Recovery {

    public interface Source {
        List<SignedNostrEvent> read(NostrFilter filter, int limit) throws Exception;
    }

    public interface Handler {
        void accept(SignedNostrEvent event) throws Exception;
    }

    static final int LIMIT = 256;
    private final Bids bids;
    private final Negotiations protocol;
    private final String owner;
    private final VerifiedNostrPool pool;

    public Recovery(Bids bids, Negotiations protocol, String owner, VerifiedNostrPool pool) {
        this.bids = bids;
        this.protocol = protocol;
        this.owner = owner;
        this.pool = pool;
    }

    /** Inclusive Nostr timestamps. Never infer that a full last second has been exhausted. */
    static boolean pages(Source source, NostrFilter filter, long start, long end, Handler consume) throws Exception {
        if (end < start) return true;
        List<SignedNostrEvent> page = source.read(
            filter.clone().since(Instant.ofEpochSecond(start)).until(Instant.ofEpochSecond(end)),
            LIMIT
        );
        if (page.size() >= LIMIT) {
            if (start < end) {
                long mid = start + (end - start) / 2;
                return pages(source, filter, mid + 1, end, consume) && pages(source, filter, start, mid, consume);
            }
            List<String> authors = filter.getAuthors();
            if (authors == null || authors.size() < 2) return false;
            for (int i = 0; i < 2; i++) {
                NostrFilter partition = new NostrFilter();
                for (int kind : filter.getKinds()) partition.withKind(kind);
                for (String author : authors.subList(
                    i * authors.size() / 2,
                    (i + 1) * authors.size() / 2
                )) partition.withAuthor(author);
                if (!pages(source, partition, start, end, consume)) return false;
            }
            return true;
        }
        List<SignedNostrEvent> ordered = new ArrayList<>(page);
        ordered.sort(Comparator.comparing(SignedNostrEvent::getCreatedAt).reversed().thenComparing(SignedNostrEvent::getId));
        for (SignedNostrEvent event : ordered) consume.accept(event);
        return true;
    }

    private void stream(String relay, String name, NostrFilter filter, long start, long end, Handler consume) throws Exception {
        long from = bids.checkpoint(relay, name, start);
        try {
            if (
                !pages((f, n) -> Network.page(pool, relay, f, n, 6), filter, from, end, consume)
            ) throw new IllegalStateException("Saturated second");
            bids.checkpoint(relay, name, end, true);
        } catch (Exception e) {
            bids.checkpoint(relay, name, from, false);
            throw e;
        }
    }

    public void recover(String relay) throws Exception {
        long end = Instant.now().getEpochSecond(), start = end - 3650L * 86400;
        stream(relay, "delegated", new NostrFilter().withKind(30100).withTag("D", owner), start, end, protocol::revision);
        // Use the entire useful lifetime for changed author groups. A new group must not inherit another's cursor.
        String after = "";
        while (true) {
            List<String> group = bids.authors(after);
            if (group.isEmpty()) break;
            NostrFilter revisions = new NostrFilter().withKind(30100).withKind(5);
            for (String author : group) revisions.withAuthor(author);
            if (
                !pages(
                    (f, n) -> Network.page(pool, relay, f, n, 6),
                    revisions,
                    start,
                    end,
                    event -> {
                        if (event.getKind() == 5) bids.cancel(event); else protocol.revision(event);
                    }
                )
            ) throw new IllegalStateException("Incomplete author history");
            after = group.getLast();
        }
        stream(
            relay,
            "signals",
            new NostrFilter().withKind(30101).withTag("p", owner),
            bids.earliestWaiting(end),
            end,
            event -> {
                if (event.getFirstTagFirstValue("y") == null) protocol.signal(event);
            }
        );
    }
}
