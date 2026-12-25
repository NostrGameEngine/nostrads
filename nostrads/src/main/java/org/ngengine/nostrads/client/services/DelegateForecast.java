/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.client.services;

import java.util.Map;
import org.ngengine.nostrads.protocol.BidPerformance;

/**
 * A previously observed forecast can be compared once with the following
 * interval. Cached values never substitute for signed reports in selection.
 */
final class DelegateForecast {

    final long created;
    private final long seen;
    final int score;
    final int sample;

    DelegateForecast(BidPerformance report, long now) {
        this(report.created(), now, report.score(), report.sample());
    }

    private DelegateForecast(long created, long seen, int score, int sample) {
        this.created = created;
        this.seen = seen;
        this.score = score;
        this.sample = sample;
    }

    boolean canCompare(BidPerformance next) {
        return seen < next.created() && next.created() == created + BidPerformance.INTERVAL_SECONDS && next.outcomeSample() > 0;
    }

    boolean expired(long now) {
        return now - created >= BidPerformance.INTERVAL_SECONDS + BidPerformance.LIFETIME_SECONDS;
    }

    Map<String, Number> snapshot() {
        return Map.of("created", created, "seen", seen, "score", score, "sample", sample);
    }

    static DelegateForecast restore(Map<?, ?> data, long now) {
        for (String key : new String[] { "created", "seen", "score", "sample" }) {
            Object value = data.get(key);
            if (!(value instanceof Number)) return null;
            double n = ((Number) value).doubleValue();
            if (!(n >= 0 && n <= 1e12 && n == Math.floor(n))) return null;
        }
        long created = ((Number) data.get("created")).longValue();
        long seen = ((Number) data.get("seen")).longValue();
        long score = ((Number) data.get("score")).longValue();
        long sample = ((Number) data.get("sample")).longValue();
        if (
            seen < created ||
            seen > now ||
            score > 10000 ||
            sample < BidPerformance.MIN_SAMPLE ||
            sample > BidPerformance.EXCLUSION_SAMPLE
        ) return null;
        DelegateForecast result = new DelegateForecast(created, seen, (int) score, (int) sample);
        return result.expired(now) ? null : result;
    }
}
