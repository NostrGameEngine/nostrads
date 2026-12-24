/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.delegate;

import java.util.Arrays;

/** Bounded sample of the most recent latencies, reported in microseconds. */
public final class Histogram {

    private final long[] samples = new long[8192];
    private int index, count;

    public synchronized void add(long nanos) {
        samples[index] = nanos / 1000;
        index = (index + 1) % samples.length;
        count = Math.min(count + 1, samples.length);
    }

    public synchronized String percentiles() {
        if (count == 0) return "0/0/0";
        long[] sorted = Arrays.copyOf(samples, count);
        Arrays.sort(sorted);
        return sorted[(count - 1) * 50 / 100] + "/" + sorted[(count - 1) * 95 / 100] + "/" + sorted[(count - 1) * 99 / 100];
    }
}
