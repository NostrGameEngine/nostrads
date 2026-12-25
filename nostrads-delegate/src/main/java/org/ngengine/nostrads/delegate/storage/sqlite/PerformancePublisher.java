/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.delegate.storage.sqlite;

import static org.ngengine.nostrads.client.services.delegate.InteractionPolicy.*;
import static org.ngengine.nostrads.delegate.storage.sqlite.Database.*;

import java.util.ArrayList;
import java.util.List;
import org.ngengine.nostr4j.event.SignedNostrEvent;
import org.ngengine.nostr4j.signer.NostrSigner;
import org.ngengine.nostrads.protocol.BidPerformance;

/**
 * Publish a pair of independent NIP-32 estimates from completed windows.
 * Grouping by address keeps earlier revisions in the sample after an edit.
 */
public final class PerformancePublisher {

    private final Outbox out;
    private final NostrSigner signer;
    private long emitted = -1;

    private record Sample(
        String target,
        double attempts,
        double confirmed,
        double paid,
        double failed,
        double resolved,
        double recentPaid
    ) {}

    public PerformancePublisher(Outbox out, NostrSigner signer) {
        this.out = out;
        this.signer = signer;
    }

    private List<Sample> samples(long current) throws Exception {
        // A small time table avoids depending on optional SQLite math extensions.
        // The latest interval is capped separately and contains only known outcomes.
        String query =
            """
            WITH RECURSIVE ages(bucket,weight) AS (
                SELECT ?,1.0 UNION ALL SELECT bucket-1,weight*? FROM ages WHERE bucket>?
            ), observations AS (
                SELECT b.author,b.d,i.viewer,i.attempts n,i.confirmed c,i.paid p,i.failed f,
                       a.weight w, i.bucket=? recent
                FROM ages a JOIN interaction_counts i ON i.bucket=a.bucket
                JOIN bids b ON b.bid_id=i.bid_id WHERE i.viewer<>''
            ), subjects AS (
                SELECT '30100:'||author||':'||d target,* FROM observations
                UNION ALL SELECT author,* FROM observations
            ), per_viewer AS (
                SELECT target,viewer,sum(n*w) n,sum(c*w) c,sum(p*w) p,sum(f*w) f,
                       sum((n-c+p+f)*recent) resolved,sum(p*recent) recent_paid
                FROM subjects GROUP BY target,viewer
            ), weighted AS (
                SELECT *,min(1.0,1.0*?/n) cap,1.0*?/max(?,resolved) recent_cap FROM per_viewer
            )
            SELECT target,sum(min(n,?)),sum(c*cap),sum(p*cap),sum(f*cap),
                   sum(min(resolved,?)),sum(recent_paid*recent_cap)
            FROM weighted GROUP BY target HAVING sum(min(n,?))>=?
            """;
        return out.bids.db.read(c ->
            rows(
                c,
                query,
                r ->
                    new Sample(
                        r.getString(1),
                        r.getDouble(2),
                        r.getDouble(3),
                        r.getDouble(4),
                        r.getDouble(5),
                        r.getDouble(6),
                        r.getDouble(7)
                    ),
                current - 1,
                DECAY,
                current - REPORT_BUCKETS,
                current - 1,
                VIEWER_CAP,
                VIEWER_CAP,
                VIEWER_CAP,
                VIEWER_CAP,
                VIEWER_CAP,
                VIEWER_CAP,
                BidPerformance.MIN_SAMPLE
            )
        );
    }

    public synchronized void tick() throws Exception {
        long current = bucket(out.bids.now());
        if (current <= emitted) return;
        long timestamp = current * BUCKET_SECONDS;
        // A restart in the middle of a bucket may replay a batch. The fixed timestamp
        // gives identical samples the same event ID and outbox insertion is idempotent.
        List<SignedNostrEvent> batch = new ArrayList<>();
        for (Sample sample : samples(current)) {
            if (bucket(out.bids.now()) != current) return;
            batch.add(
                signer
                    .sign(
                        BidPerformance.label(
                            sample.target,
                            sample.attempts,
                            sample.confirmed,
                            sample.paid,
                            sample.failed,
                            timestamp,
                            sample.resolved,
                            sample.recentPaid
                        )
                    )
                    .await()
            );
            if (batch.size() == 32) {
                enqueue(batch, timestamp);
                batch.clear();
            }
        }
        if (!batch.isEmpty()) enqueue(batch, timestamp);
        emitted = current;
    }

    private void enqueue(List<SignedNostrEvent> events, long timestamp) throws Exception {
        out.bids.db.write(c -> {
            for (SignedNostrEvent event : events) {
                String target = event.getFirstTagFirstValue("a");
                if (target == null) target = event.getFirstTagFirstValue("p");
                out.append(
                    c,
                    event.getId(),
                    "performance",
                    target,
                    event.toEventJSON(),
                    timestamp + BidPerformance.LIFETIME_SECONDS,
                    null,
                    out.relays
                );
            }
            return null;
        });
    }
}
