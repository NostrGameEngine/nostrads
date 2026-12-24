/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.delegate;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Bounded public data, single flight per key. A failed operation is never a negative cache hit. */
final class LookupCache<T> {

    private record Entry<T>(T value, long until) {}

    private final Map<String, Entry<T>> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<String, CompletableFuture<T>> pending = new HashMap<>();
    private final int capacity;
    private final long ttl;
    private final LongAdder hits = new LongAdder(), misses = new LongAdder(), joined = new LongAdder(), evicted =
        new LongAdder();

    LookupCache(int capacity, int seconds) {
        this.capacity = capacity;
        ttl = Duration.ofSeconds(seconds).toNanos();
    }

    synchronized List<String> keys() {
        long now = System.nanoTime();
        entries.values().removeIf(entry -> entry.until <= now);
        return new ArrayList<>(entries.keySet());
    }

    synchronized T peek(String key) {
        Entry<T> entry = entries.get(key);
        return entry == null ? null : entry.value();
    }

    synchronized void invalidate(String key) {
        entries.remove(key);
        pending.remove(key);
    }

    T get(String key, Callable<T> read) throws Exception {
        CompletableFuture<T> future;
        boolean owner;
        synchronized (this) {
            Entry<T> entry = entries.get(key);
            if (entry != null && entry.until > System.nanoTime()) {
                hits.increment();
                return entry.value;
            }
            owner = !pending.containsKey(key);
            future = pending.computeIfAbsent(key, k -> new CompletableFuture<>());
        }
        if (!owner) {
            joined.increment();
            return future.get(12, TimeUnit.SECONDS);
        }
        misses.increment();
        try {
            T result = read.call();
            synchronized (this) {
                if (pending.get(key) == future) {
                    entries.put(
                        key,
                        new Entry<>(result, System.nanoTime() + (result == null ? Duration.ofSeconds(30).toNanos() : ttl))
                    );
                    if (entries.size() > capacity) {
                        entries.remove(entries.keySet().iterator().next());
                        evicted.increment();
                    }
                }
            }
            future.complete(result);
            return result;
        } catch (Exception e) {
            future.completeExceptionally(e);
            throw e;
        } finally {
            synchronized (this) {
                pending.remove(key, future);
            }
        }
    }

    public String toString() {
        return hits + "/" + misses + "/" + joined + "/" + evicted;
    }
}
