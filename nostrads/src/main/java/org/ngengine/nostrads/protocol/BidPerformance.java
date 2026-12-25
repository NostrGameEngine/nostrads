/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.protocol;

import java.time.Instant;
import java.util.List;
import org.ngengine.nostr4j.event.NostrEvent;
import org.ngengine.nostr4j.event.SignedNostrEvent;
import org.ngengine.nostr4j.event.UnsignedNostrEvent;

/**
 * NIP-32 performance reports. Creative reputation follows the address across edits.
 * Only the delegate of the current bid can speak for either address or author.
 */
public final class BidPerformance {

    public static final String NAMESPACE = "org.ngengine.nostrads.performance";
    public static final int INTERVAL_SECONDS = 600;
    public static final int LIFETIME_SECONDS = 2 * INTERVAL_SECONDS;
    public static final int MIN_SAMPLE = 20;
    public static final int EXCLUSION_SAMPLE = 5000;
    private static final int[] SAMPLE_FLOORS = { 20, 50, 100, 250, 500, 1000, EXCLUSION_SAMPLE };

    private final String target;
    private final int score;
    private final int sample;
    private final long created;
    private final int outcome;
    private final int outcomeSample;

    private BidPerformance(String target, int score, int sample, long created, int outcome, int outcomeSample) {
        this.target = target;
        this.score = score;
        this.sample = sample;
        this.created = created;
        this.outcome = outcome;
        this.outcomeSample = outcomeSample;
    }

    private static int sampleFloor(double n) {
        int floor = 0;
        for (int value : SAMPLE_FLOORS) if (value <= n) floor = value;
        return floor;
    }

    /** Publish only an estimate and a sample band. No per-viewer statistics leave the delegate. */
    public static UnsignedNostrEvent label(String target, double n, double c, double paid, double failed, long created) {
        return label(target, n, c, paid, failed, created, 0, 0);
    }

    /**
     * The optional outcome covers only the most recent closed interval. A client
     * can compare it to a forecast it saw before that interval ended.
     */
    public static UnsignedNostrEvent label(
        String target,
        double n,
        double c,
        double paid,
        double failed,
        long created,
        double resolved,
        double recentPaid
    ) {
        if (
            n < MIN_SAMPLE ||
            !Double.isFinite(n + c + paid + failed + resolved + recentPaid) ||
            resolved < 0 ||
            recentPaid < 0 ||
            recentPaid > resolved + 1e-6 ||
            c < 0 ||
            c > n + 1e-6 ||
            paid < 0 ||
            failed < 0 ||
            paid + failed > c + 1e-6
        ) {
            throw new IllegalArgumentException("Invalid performance sample");
        }
        double conversion = (c + 1.0) / (n + 2.0);
        double settlement = (paid + 2.0) / (paid + failed + 4.0);
        int score = (int) (10000 * conversion * settlement);
        // A nonzero observed yield must not be rounded into a hard exclusion.
        if (paid > 0) score = Math.max(1, score);
        UnsignedNostrEvent report = new UnsignedNostrEvent()
            .withKind(1985)
            .createdAt(Instant.ofEpochSecond(created))
            .withTag("L", NAMESPACE)
            .withTag("l", String.valueOf(score), NAMESPACE)
            .withTag(target.startsWith("30100:") ? "a" : "p", target)
            .withTag("sample", String.valueOf(sampleFloor(n)))
            .withExpiration(Instant.ofEpochSecond(created + LIFETIME_SECONDS))
            .withContent("");
        if (resolved >= MIN_SAMPLE) {
            int rate = (int) Math.min(10000, 10000 * recentPaid / resolved);
            report.withTag("outcome", String.valueOf(rate), String.valueOf(sampleFloor(resolved)));
        }
        return report;
    }

    /** Validate the envelope once. The caller must additionally match the signer and target to a bid. */
    public static BidPerformance parse(SignedNostrEvent event, long now) {
        try {
            if (event.getKind() != 1985) return null;
            long created = event.getCreatedAt().getEpochSecond();
            if (
                created > now ||
                now - created >= LIFETIME_SECONDS ||
                event.getExpiration() == null ||
                event.getExpiration().getEpochSecond() != created + LIFETIME_SECONDS
            ) return null;
            String target = null;
            int score = -1, sample = 0, outcome = -1, outcomeSample = 0;
            boolean namespace = false, expiration = false;
            for (List<String> tag : event.getTagRows()) {
                if (tag.size() < 2) return null;
                String value = tag.get(1);
                switch (tag.get(0)) {
                    case "L":
                        if (namespace || !NAMESPACE.equals(value)) return null;
                        namespace = true;
                        break;
                    case "l":
                        if (score != -1 || tag.size() != 3 || !NAMESPACE.equals(tag.get(2))) return null;
                        score = Integer.parseInt(value);
                        if (score < 0 || score > 10000) return null;
                        break;
                    case "a":
                    case "p":
                        if (target != null || "a".equals(tag.get(0)) != value.startsWith("30100:")) return null;
                        target = value;
                        break;
                    case "e":
                    case "r":
                    case "t":
                        return null;
                    case "sample":
                        if (sample != 0) return null;
                        sample = Integer.parseInt(value);
                        if (sample < MIN_SAMPLE || sampleFloor(sample) != sample) return null;
                        break;
                    case "outcome":
                        if (outcome != -1 || tag.size() != 3) return null;
                        outcome = Integer.parseInt(value);
                        outcomeSample = Integer.parseInt(tag.get(2));
                        if (
                            outcome < 0 ||
                            outcome > 10000 ||
                            outcomeSample < MIN_SAMPLE ||
                            sampleFloor(outcomeSample) != outcomeSample
                        ) return null;
                        break;
                    case "expiration":
                        if (expiration) return null;
                        expiration = true;
                        break;
                }
            }
            if (
                !namespace ||
                !expiration ||
                target == null ||
                score < 0 ||
                sample == 0 ||
                !event.getId().equals(NostrEvent.computeEventId(event.getPubkey().asHex(), event)) ||
                !event.verify()
            ) return null;
            return new BidPerformance(target, score, sample, created, outcome, outcomeSample);
        } catch (Exception malformed) {
            return null;
        }
    }

    public String target() {
        return target;
    }

    public int score() {
        return score;
    }

    public long created() {
        return created;
    }

    public int sample() {
        return sample;
    }

    public int outcome() {
        return outcome;
    }

    public int outcomeSample() {
        return outcomeSample;
    }

    public boolean current(long now) {
        return now >= created && now < created + LIFETIME_SECONDS;
    }

    public double yieldRatio(double priceRatio) {
        return Math.min(100.0, priceRatio) * score / 10000.0;
    }

    public boolean supersedes(BidPerformance previous) {
        return (
            previous == null ||
            created > previous.created ||
            (created == previous.created && (score < previous.score || (score == previous.score && sample > previous.sample)))
        );
    }

    /** A rare conversion can be worthwhile when it pays proportionately more. */
    public double evidence(long now, double priceRatio, double reference) {
        if (!current(now)) return 0;
        double value = yieldRatio(priceRatio);
        return sample / (sample + 50.0) * (value - reference) / (value + reference);
    }
}
