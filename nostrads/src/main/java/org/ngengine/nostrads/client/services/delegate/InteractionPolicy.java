/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.client.services.delegate;

import org.ngengine.nostrads.protocol.BidPerformance;

/**
 * Compare completed confirmation windows for a single bid. The caller excludes
 * the viewer from both peer counts. Low conversion is normal for some campaigns.
 */
public final class InteractionPolicy {

    public static final int BUCKET_SECONDS = BidPerformance.INTERVAL_SECONDS;
    // Abuse signals should clear faster than the public performance estimate.
    public static final int BUCKETS = 6;
    public static final int REPORT_BUCKETS = 48 * 3600 / BUCKET_SECONDS;
    public static final int HALF_LIFE_BUCKETS = 3 * 3600 / BUCKET_SECONDS;
    public static final double DECAY = Math.pow(0.5, 1.0 / HALF_LIFE_BUCKETS);
    public static final int MIN_PEERS = 5;
    public static final int VIEWER_CAP = 5;
    public static final int MIN_BID_ATTEMPTS = BidPerformance.EXCLUSION_SAMPLE;

    private InteractionPolicy() {}

    public static long bucket(long seconds) {
        return Math.floorDiv(seconds, BUCKET_SECONDS);
    }

    /** Require a substantial, diverse sample of fully elapsed windows before pausing a bid. */
    public static boolean coolingDown(long cappedAttempts, long confirmed) {
        return cappedAttempts >= MIN_BID_ATTEMPTS && confirmed == 0;
    }

    public static int difficulty(long attempts, long confirmed, long peerAttempts, long peerConfirmed, long peers) {
        if (attempts < 5 || peerAttempts < 20 || peers < MIN_PEERS) return 0;
        // Conservative comparison of the two rates. Smoothing keeps all-success
        // and all-failure samples from having zero estimated variance.
        double own = (confirmed + 1.0) / (attempts + 2.0);
        double other = (peerConfirmed + 1.0) / (peerAttempts + 2.0);
        double error = Math.sqrt(own * (1 - own) / (attempts + 2) + other * (1 - other) / (peerAttempts + 2));
        double gap = other - own - 2.5 * error;
        if (gap <= 0) return 0;
        return Math.min(12, 6 + (int) (gap * 10));
    }
}
