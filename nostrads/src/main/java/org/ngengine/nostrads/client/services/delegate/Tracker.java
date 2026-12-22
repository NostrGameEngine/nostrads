/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 *
 * 1. Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 *
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 *
 * 3. Neither the name of the copyright holder nor the names of its
 *    contributors may be used to endorse or promote products derived from
 *    this software without specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
 * FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
 * DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
 * SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
 * CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
 * OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
 * OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */

package org.ngengine.nostrads.client.services.delegate;

import java.io.Closeable;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.ngengine.platform.AsyncExecutor;
import org.ngengine.platform.NGEPlatform;
import org.ngengine.platform.VStore;

public class Tracker implements Closeable {

    private static final java.util.logging.Logger logger = java.util.logging.Logger.getLogger(Tracker.class.getName());
    private static final int MAX_TRACKED_KEYS = 4096;
    private static final int MAX_COUNTERS_PER_KEY = 8;
    private static final int MAX_PERSISTED_BYTES = 4 * 1024 * 1024;
    // Queue waits release JVM virtual-thread carriers and also work with TeaVM cooperative tasks.
    private final ArrayBlockingQueue<Boolean> stateLock = new ArrayBlockingQueue<>(1);
    private final VStore store;
    private final Map<String, Map<String, TrackedCounter>> tracked = new HashMap<>();
    private final AsyncExecutor cleanupExecutor;
    private final Runnable closer;

    public Tracker(VStore store) {
        this.store = store;
        stateLock.add(Boolean.TRUE);
        String path = "nostrads/tracker";
        Map<String, Map<String, Object>> data = null;
        try {
            if (store.exists(path).await()) {
                byte[] json = store.readFully(path).await();
                if (json.length > MAX_PERSISTED_BYTES) {
                    throw new IllegalStateException("Persisted payout tracker exceeds maximum size");
                }
                data = NGEPlatform.get().fromJSON(new String(json, StandardCharsets.UTF_8), Map.class);
            }
        } catch (Exception e) {
            throw new IllegalStateException("Failed to load persisted payout tracker", e);
        }
        if (data != null) {
            for (Map.Entry<String, Map<String, Object>> entry : data.entrySet()) {
                if (tracked.size() >= MAX_TRACKED_KEYS) throw new IllegalStateException("Too many persisted tracker keys");
                String key = entry.getKey();
                validateName(key, "tracker key");
                Map<String, Object> counters = entry.getValue();
                if (counters == null || counters.size() > MAX_COUNTERS_PER_KEY) {
                    throw new IllegalStateException("Invalid persisted tracker counters");
                }
                Map<String, TrackedCounter> counterMap = new HashMap<>();
                for (Map.Entry<String, Object> c : counters.entrySet()) {
                    validateName(c.getKey(), "counter name");
                    if (!(c.getValue() instanceof Map<?, ?>)) throw new IllegalStateException("Invalid persisted counter");
                    counterMap.put(c.getKey(), TrackedCounter.fromMap((Map<String, Object>) c.getValue()));
                }
                tracked.put(key, counterMap);
            }
        }
        this.cleanupExecutor = NGEPlatform.get().newAsyncExecutor();
        cleanupLoop();
        this.closer = NGEPlatform.get().registerFinalizer(this, () -> cleanupExecutor.close());
    }

    public boolean tryConsume(String key, String counter, long resetIntervalSeconds, long maxValue, long amount) {
        return reserve(key, counter, resetIntervalSeconds, maxValue, amount) != null;
    }

    public Long reserve(String key, String counter, long resetIntervalSeconds, long maxValue, long amount) {
        acquireStateLock();
        try {
            validateName(key, "tracker key");
            validateName(counter, "counter name");
            if (resetIntervalSeconds <= 0 || maxValue < 0 || amount <= 0) {
                throw new IllegalArgumentException("Invalid tracker interval, maximum, or amount");
            }
            if (!tracked.containsKey(key) && tracked.size() >= MAX_TRACKED_KEYS) {
                throw new IllegalStateException("Payout tracker capacity reached");
            }
            Map<String, TrackedCounter> counters = tracked.computeIfAbsent(key, k -> new HashMap<>());
            if (!counters.containsKey(counter) && counters.size() >= MAX_COUNTERS_PER_KEY) {
                throw new IllegalStateException("Payout counter capacity reached");
            }
            TrackedCounter tc = counters.computeIfAbsent(
                counter,
                k -> new TrackedCounter(0, 0, resetIntervalSeconds, maxValue)
            );
            long previousValue = tc.value;
            long previousReset = tc.lastReset;
            long previousInterval = tc.resetIntervalSeconds;
            long previousMax = tc.maxValue;
            Map<Long, Long> previousWindows = new LinkedHashMap<>(tc.previousWindows);
            tc.resetIntervalSeconds = resetIntervalSeconds;
            tc.maxValue = maxValue;
            if (amount > maxValue) {
                tc.resetIntervalSeconds = previousInterval;
                tc.maxValue = previousMax;
                return null;
            }
            Instant now = Instant.now();
            if (tc.lastReset == 0 || now.getEpochSecond() - tc.lastReset >= tc.resetIntervalSeconds) {
                if (tc.lastReset != 0) {
                    tc.previousWindows.put(tc.lastReset, tc.value);
                    while (tc.previousWindows.size() > 3) tc.previousWindows.remove(
                        tc.previousWindows.keySet().iterator().next()
                    );
                }
                tc.value = 0;
                tc.lastReset = now.getEpochSecond();
            }
            if (tc.value > maxValue || amount > maxValue - tc.value) {
                tc.resetIntervalSeconds = previousInterval;
                tc.maxValue = previousMax;
                return null;
            }
            tc.value += amount;
            try {
                commit();
            } catch (RuntimeException e) {
                tc.value = previousValue;
                tc.lastReset = previousReset;
                tc.resetIntervalSeconds = previousInterval;
                tc.maxValue = previousMax;
                tc.previousWindows.clear();
                tc.previousWindows.putAll(previousWindows);
                throw e;
            }
            return tc.lastReset;
        } finally {
            releaseStateLock();
        }
    }

    public void refund(String key, String counter, long amount, Long window) {
        acquireStateLock();
        try {
            if (amount <= 0) return;
            Map<String, TrackedCounter> counters = tracked.get(key);
            if (counters == null) return;
            TrackedCounter tc = counters.get(counter);
            if (tc == null || window == null || tc.lastReset != window.longValue()) return;
            Instant now = Instant.now();
            if (tc.lastReset == 0 || now.getEpochSecond() - tc.lastReset >= tc.resetIntervalSeconds) {
                return;
            }
            long previous = tc.value;
            tc.value = Math.max(0, tc.value - amount);
            try {
                commit();
            } catch (RuntimeException e) {
                tc.value = previous;
                throw e;
            }
        } finally {
            releaseStateLock();
        }
    }

    public void settleRoutingFee(String key, String counter, long reserved, Long actual, Long window) {
        if (reserved < 0 || (actual != null && actual < 0)) throw new IllegalArgumentException("Invalid routing fee");
        if (actual == null || window == null) return;
        acquireStateLock();
        try {
            Map<String, TrackedCounter> counters = tracked.get(key);
            TrackedCounter tc = counters == null ? null : counters.get(counter);
            if (tc == null) return;
            boolean current = tc.lastReset == window.longValue();
            Long saved = current ? tc.value : tc.previousWindows.get(window);
            if (saved == null) return;
            long previous = saved;
            long adjusted;
            if (actual <= reserved) {
                adjusted = Math.max(0, previous - (reserved - actual));
            } else {
                long additional = actual - reserved;
                adjusted = additional > Long.MAX_VALUE - previous ? Long.MAX_VALUE : previous + additional;
            }
            if (current) tc.value = adjusted; else tc.previousWindows.put(window, adjusted);
            try {
                commit();
            } catch (RuntimeException e) {
                if (current) tc.value = previous; else tc.previousWindows.put(window, previous);
                throw e;
            }
        } finally {
            releaseStateLock();
        }
    }

    public long getValue(String key, String counter) {
        acquireStateLock();
        try {
            Map<String, TrackedCounter> counters = tracked.get(key);
            if (counters == null) return 0;
            TrackedCounter tc = counters.get(counter);
            if (tc == null) return 0;
            Instant now = Instant.now();
            if (tc.lastReset == 0 || now.getEpochSecond() - tc.lastReset >= tc.resetIntervalSeconds) {
                return 0;
            }
            return tc.value;
        } finally {
            releaseStateLock();
        }
    }

    private void cleanupLoop() {
        this.cleanupExecutor.runLater(
                () -> {
                    acquireStateLock();
                    try {
                        Instant now = Instant.now();
                        AtomicBoolean changed = new AtomicBoolean(false);
                        tracked
                            .entrySet()
                            .removeIf(trackedEntry -> {
                                Map<String, TrackedCounter> counters = trackedEntry.getValue();
                                counters
                                    .entrySet()
                                    .removeIf(entry -> {
                                        TrackedCounter tc = entry.getValue();
                                        if (
                                            tc.lastReset != 0 &&
                                            now.getEpochSecond() - tc.lastReset >= tc.resetIntervalSeconds * 3
                                        ) {
                                            changed.set(true);
                                            return true;
                                        }
                                        return false;
                                    });
                                if (counters.isEmpty()) {
                                    changed.set(true);
                                    return true;
                                }
                                return false;
                            });
                        if (changed.get()) {
                            commit();
                        }
                    } finally {
                        releaseStateLock();
                    }
                    cleanupLoop();
                    return null;
                },
                5000,
                TimeUnit.MILLISECONDS
            );
    }

    private void acquireStateLock() {
        boolean interrupted = false;
        while (true) {
            try {
                stateLock.take();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private void releaseStateLock() {
        stateLock.add(Boolean.TRUE);
    }

    // Called only while the state lock is held, including the durable write and rollback.
    private void commit() {
        try {
            Map<String, Map<String, Object>> serializable = new HashMap<>();
            for (Map.Entry<String, Map<String, TrackedCounter>> entry : tracked.entrySet()) {
                Map<String, Object> counters = new HashMap<>();
                for (Map.Entry<String, TrackedCounter> c : entry.getValue().entrySet()) {
                    counters.put(c.getKey(), c.getValue().toMap());
                }
                serializable.put(entry.getKey(), counters);
            }
            String json = NGEPlatform.get().toJSON(serializable);
            store.writeFully("nostrads/tracker", json.getBytes(StandardCharsets.UTF_8)).await();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to persist payout tracker", e);
        }
    }

    private static void validateName(String value, String label) {
        if (value == null || value.length() == 0 || value.length() > 128 || !value.matches("[A-Za-z0-9:_-]+")) {
            throw new IllegalArgumentException("Invalid " + label);
        }
    }

    @Override
    public void close() {
        closer.run();
    }

    private static class TrackedCounter {

        long value;
        long lastReset;
        long resetIntervalSeconds;
        long maxValue;
        final Map<Long, Long> previousWindows = new LinkedHashMap<>();

        TrackedCounter(long value, long lastReset, long resetIntervalSeconds, long maxValue) {
            this.value = value;
            this.lastReset = lastReset;
            this.resetIntervalSeconds = resetIntervalSeconds;
            this.maxValue = maxValue;
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = new HashMap<>();
            m.put("value", value);
            m.put("lastReset", lastReset);
            m.put("resetIntervalSeconds", resetIntervalSeconds);
            m.put("maxValue", maxValue);
            Map<String, Long> previous = new LinkedHashMap<>();
            previousWindows.forEach((window, amount) -> previous.put(window.toString(), amount));
            if (!previous.isEmpty()) m.put("previousWindows", previous);
            return m;
        }

        static TrackedCounter fromMap(Map<String, Object> m) {
            TrackedCounter counter = new TrackedCounter(
                ((Number) m.getOrDefault("value", 0)).longValue(),
                ((Number) m.getOrDefault("lastReset", 0)).longValue(),
                ((Number) m.getOrDefault("resetIntervalSeconds", 0)).longValue(),
                ((Number) m.getOrDefault("maxValue", 0)).longValue()
            );
            Object previous = m.get("previousWindows");
            if (previous != null) {
                if (!(previous instanceof Map<?, ?>) || ((Map<?, ?>) previous).size() > 3) {
                    throw new IllegalStateException("Invalid previous tracker windows");
                }
                Map<?, ?> windows = (Map<?, ?>) previous;
                java.util.TreeMap<Long, Long> ordered = new java.util.TreeMap<>();
                windows.forEach((key, value) -> {
                    if (!(key instanceof String) || !(value instanceof Number)) throw new IllegalStateException(
                        "Invalid previous tracker window"
                    );
                    long timestamp = Long.parseLong((String) key);
                    long amount = ((Number) value).longValue();
                    if (timestamp <= 0 || amount < 0) throw new IllegalStateException("Invalid previous tracker window");
                    ordered.put(timestamp, amount);
                });
                counter.previousWindows.putAll(ordered);
            }
            return counter;
        }
    }
}
