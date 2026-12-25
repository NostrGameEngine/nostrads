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

import java.sql.Connection;
import java.sql.SQLException;
import org.ngengine.nostrads.client.services.delegate.InteractionPolicy;

/** Update the viewer and the aggregate (empty key) in the offer's terminal transaction. */
final class Interactions {

    private Interactions() {}

    static void record(Connection c, String bid, String viewer, long seconds, boolean confirmed) throws SQLException {
        update(
            c,
            "INSERT INTO interaction_counts(bid_id,viewer,bucket,attempts,confirmed) VALUES(?,?,?,1,?),(?, '',?,1,?) " +
            "ON CONFLICT DO UPDATE SET attempts=attempts+1,confirmed=confirmed+excluded.confirmed",
            bid,
            viewer,
            bucket(seconds),
            confirmed ? 1 : 0,
            bid,
            bucket(seconds),
            confirmed ? 1 : 0
        );
    }

    /** Count a large group of offers expiring at the bid deadline in one statement. */
    static void recordExpiredBid(Connection c, String bid) throws SQLException {
        update(
            c,
            "WITH missed AS (SELECT bid_id,viewer,expires_at/? bucket FROM offers " +
            "WHERE bid_id=? AND state='WAITING' AND confirmation_required=1 AND payment_requested_at IS NOT NULL AND confirmed_at IS NULL) " +
            "INSERT INTO interaction_counts(bid_id,viewer,bucket,attempts,confirmed) " +
            "SELECT bid_id,viewer,bucket,count(*),0 FROM (SELECT * FROM missed UNION ALL SELECT bid_id,'',bucket FROM missed) " +
            "GROUP BY bid_id,viewer,bucket ON CONFLICT DO UPDATE SET attempts=attempts+excluded.attempts",
            BUCKET_SECONDS,
            bid
        );
    }

    // Only the publisher leg contributes. Fee reconciliation and delegate payments do not count.
    static void settle(Connection c, String bid, String viewer, long deadline, boolean paid) throws SQLException {
        update(
            c,
            "UPDATE interaction_counts SET paid=paid+?,failed=failed+? WHERE bid_id=? AND viewer=? AND bucket=?",
            paid ? 1 : 0,
            paid ? 0 : 1,
            bid,
            viewer,
            bucket(deadline)
        );
    }

    // Group by deadline, not callback time, so early conversions cannot skew the peer rate.
    static boolean coolingDown(Connection c, String bid, long now) throws SQLException {
        long first = bucket(now) - BUCKETS, last = bucket(now) - 1;
        long attempts = number(
            c,
            "SELECT sum(attempts) FROM interaction_counts WHERE bid_id=? AND viewer='' " +
            "AND bucket BETWEEN ? AND ? HAVING sum(confirmed)=0",
            bid,
            first,
            last
        );
        if (attempts < MIN_BID_ATTEMPTS) return false;
        long capped = number(
            c,
            "SELECT sum(min(n,?)) FROM (SELECT sum(attempts) n FROM interaction_counts " +
            "WHERE bid_id=? AND bucket BETWEEN ? AND ? AND viewer<>'' GROUP BY viewer)",
            VIEWER_CAP,
            bid,
            first,
            last
        );
        return InteractionPolicy.coolingDown(capped, 0);
    }

    static int required(Connection c, String bid, String viewer, long now) throws SQLException {
        long first = bucket(now) - BUCKETS;
        long[] counts = new long[4];
        for (long[] row : rows(
            c,
            "SELECT viewer='',sum(attempts),sum(confirmed) FROM interaction_counts " +
            "WHERE bid_id=? AND viewer IN ('',?) AND bucket BETWEEN ? AND ? GROUP BY viewer",
            r -> new long[] { r.getInt(1), r.getLong(2), r.getLong(3) },
            bid,
            viewer,
            first,
            bucket(now) - 1
        )) {
            int offset = (int) row[0] * 2;
            counts[offset] = row[1];
            counts[offset + 1] = row[2];
        }
        if (counts[0] < 5 || counts[2] - counts[0] < 20) return 0;
        long peers = number(
            c,
            "SELECT count(*) FROM (SELECT DISTINCT viewer FROM interaction_counts " +
            "WHERE bid_id=? AND bucket BETWEEN ? AND ? AND viewer<>'' AND viewer<>? LIMIT ?)",
            bid,
            first,
            bucket(now) - 1,
            viewer,
            MIN_PEERS
        );
        return difficulty(counts[0], counts[1], counts[2] - counts[0], counts[3] - counts[1], peers);
    }

    static void prune(Connection c, long now) throws SQLException {
        update(
            c,
            "DELETE FROM interaction_counts WHERE (bid_id, viewer, bucket) IN " +
            "(SELECT bid_id, viewer, bucket FROM interaction_counts WHERE bucket<? LIMIT 1024)",
            bucket(now) - REPORT_BUCKETS
        );
    }
}
