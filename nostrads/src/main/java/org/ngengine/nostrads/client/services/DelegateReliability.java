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
 * Local observations about a delegate, independent of wallet access. Reservation
 * failures are directly observable. A forecast error only measures consistency
 * between consecutive statements by the same issuer, never proof of payment.
 */
final class DelegateReliability {

    private static final long HALF_LIFE = 6 * 3600;
    private static final long MAX_AGE = 8 * HALF_LIFE;
    private long updated;
    private double attempts;
    private double misses;
    private double predictions;
    private double error;

    private double decay(long now) {
        if (expired(now)) return 0;
        return Math.pow(0.5, Math.max(0, now - updated) / (double) HALF_LIFE);
    }

    boolean expired(long now) {
        return now - updated >= MAX_AGE;
    }

    private void advance(long now) {
        double remaining = decay(now);
        attempts *= remaining;
        misses *= remaining;
        predictions *= remaining;
        error *= remaining;
        updated = Math.max(updated, now);
    }

    void reservation(long now, double missed) {
        advance(now);
        attempts++;
        misses += missed;
    }

    void compare(long now, DelegateForecast previous, BidPerformance next) {
        advance(now);
        double predicted = previous.score / 10000.0;
        double observed = next.outcome() / 10000.0;
        double difference = predicted - observed;
        // Weight a comparison by its weaker sample and allow for sampling noise.
        int n = Math.min(previous.sample, next.outcomeSample());
        double weight = n / (n + 50.0);
        double noise = predicted * (1 - predicted) * (1.0 / previous.sample + 1.0 / next.outcomeSample());
        predictions += weight;
        error += weight * Math.max(0, difference * difference - noise);
    }

    double factor(long now) {
        double remaining = decay(now);
        double availability = 1 - 0.8 * misses * remaining / (4 + attempts * remaining);
        double consistency = 1 - 0.4 * error * remaining / (3 + predictions * remaining);
        return availability * consistency;
    }

    Map<String, Number> snapshot() {
        return Map.of("updated", updated, "attempts", attempts, "misses", misses, "predictions", predictions, "error", error);
    }

    static DelegateReliability restore(Map<?, ?> saved, long now) {
        DelegateReliability data = new DelegateReliability();
        for (String key : new String[] { "updated", "attempts", "misses", "predictions", "error" }) {
            Object value = saved.get(key);
            if (
                !(value instanceof Number) ||
                !Double.isFinite(((Number) value).doubleValue()) ||
                ((Number) value).doubleValue() < 0 ||
                ((Number) value).doubleValue() > 1e12
            ) return null;
        }
        data.updated = ((Number) saved.get("updated")).longValue();
        data.attempts = ((Number) saved.get("attempts")).doubleValue();
        data.misses = ((Number) saved.get("misses")).doubleValue();
        data.predictions = ((Number) saved.get("predictions")).doubleValue();
        data.error = ((Number) saved.get("error")).doubleValue();
        if (
            data.updated > now || data.expired(now) || data.misses > data.attempts || data.error > data.predictions
        ) return null;
        return data;
    }
}
