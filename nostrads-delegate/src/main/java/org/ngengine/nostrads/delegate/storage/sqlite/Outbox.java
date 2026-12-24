/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.delegate.storage.sqlite;

import static org.ngengine.nostrads.delegate.storage.sqlite.Database.*;

import java.sql.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/** Each relay acknowledges a specific signed event. A retry never re-signs or re-runs a settlement. */
public final class Outbox {

    public record Delivery(String id, String relay, String event, int attempt, String kind) {}

    final Bids bids;
    final List<String> relays;

    public Outbox(Bids bids, List<String> relays) {
        this.bids = bids;
        this.relays = List.copyOf(relays);
        if (relays.isEmpty()) throw new IllegalArgumentException("At least one relay is required");
    }

    void append(
        Connection c,
        String id,
        String kind,
        String ref,
        String signed,
        Long deadline,
        Long generation,
        List<String> destinations
    ) throws Exception {
        update(c, "INSERT OR IGNORE INTO outbox VALUES(?,?,?,?,?,?,'PENDING',0)", id, kind, ref, signed, deadline, generation);
        for (String url : destinations) update(c, "INSERT OR IGNORE INTO deliveries(event_id,relay) VALUES(?,?)", id, url);
    }

    public List<Delivery> due() throws Exception {
        return bids.db.read(c ->
            rows(
                c,
                "SELECT o.event_id,d.relay,o.event,d.attempts,o.kind FROM outbox o JOIN deliveries d ON d.event_id=o.event_id WHERE o.state='PENDING' AND o.next_attempt_at<=? AND d.ack=0 AND d.next_attempt_at<=? ORDER BY o.next_attempt_at LIMIT 128",
                r -> new Delivery(r.getString(1), r.getString(2), r.getString(3), r.getInt(4), r.getString(5)),
                bids.now(),
                bids.now()
            )
        );
    }

    public boolean current(Delivery d) throws Exception {
        return bids.db.read(c ->
            number(
                c,
                "SELECT EXISTS(SELECT 1 FROM outbox o JOIN deliveries d ON d.event_id=o.event_id JOIN instance i WHERE o.event_id=? AND d.relay=? AND d.ack=0 AND o.state='PENDING' AND (o.generation IS NULL OR o.generation=i.generation) AND (o.expires_at IS NULL OR o.expires_at>?) AND (o.kind<>'accept' OR EXISTS(SELECT 1 FROM offers WHERE offer_id=o.reference AND state='WAITING')))",
                d.id,
                d.relay,
                bids.now()
            ) ==
            1
        );
    }

    public void skip(Delivery d) throws Exception {
        bids.db.write(c ->
            update(
                c,
                "UPDATE outbox SET state='OBSOLETE' WHERE event_id=? AND state='PENDING' AND (generation<>(SELECT generation FROM instance) OR expires_at<=? OR (kind='accept' AND NOT EXISTS(SELECT 1 FROM offers WHERE offer_id=reference AND state='WAITING')))",
                d.id,
                bids.now()
            )
        );
    }

    public void reply(Ledger.Reply reply, String reference, long deadline) throws Exception {
        bids.db.write(c -> {
            append(c, reply.id(), "bail", reference, reply.json(), deadline, null, relays);
            return null;
        });
    }

    public void delivered(Delivery d, boolean ack) throws Exception {
        bids.db.write(c -> {
            long next = bids.now() + ThreadLocalRandom.current().nextLong(1, 2L << Math.min(9, d.attempt));
            update(
                c,
                "UPDATE deliveries SET attempts=attempts+1,ack=?,next_attempt_at=? WHERE event_id=? AND relay=? AND ack=0",
                ack ? 1 : 0,
                next,
                d.id,
                d.relay
            );
            update(
                c,
                "UPDATE outbox SET state=CASE WHEN NOT EXISTS(SELECT 1 FROM deliveries WHERE event_id=? AND ack=0) THEN 'ACK' ELSE 'PENDING' END,next_attempt_at=COALESCE((SELECT min(next_attempt_at) FROM deliveries WHERE event_id=? AND ack=0),0) WHERE event_id=? AND state='PENDING'",
                d.id,
                d.id,
                d.id
            );
            return null;
        });
    }
}
