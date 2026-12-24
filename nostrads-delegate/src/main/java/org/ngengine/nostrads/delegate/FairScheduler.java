/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.delegate;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;

/** One ticket per viewer in the ready ring, and no threads parked on per-bid permits. */
public final class FairScheduler implements AutoCloseable {

    private record Job(String id, String viewer, String bid, long queued, Runnable run, Runnable expired) {}

    private final Map<String, Deque<Job>> queues = new HashMap<>();
    private final Map<String, Integer> viewers = new HashMap<>(), bids = new HashMap<>();
    private final Deque<String> ring = new ArrayDeque<>();
    private final Set<String> seen = new HashSet<>();
    private final ThreadPoolExecutor executor;
    private final Settings settings;
    private final LongSupplier clock;
    private boolean closed;
    private int active, waiting;
    public final LongAdder rejected = new LongAdder(), timedOut = new LongAdder(), finished = new LongAdder(), failed =
        new LongAdder();
    public final Histogram latency = new Histogram(), wait = new Histogram();

    public FairScheduler(Settings settings) {
        this(settings, System::nanoTime);
    }

    FairScheduler(Settings settings, LongSupplier clock) {
        this.settings = settings;
        this.clock = clock;
        executor =
            new ThreadPoolExecutor(
                settings.workers(),
                settings.workers(),
                30,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(settings.workers()),
                Thread.ofVirtual().name("evaluate-", 0).factory()
            );
        executor.allowCoreThreadTimeOut(true);
    }

    public synchronized boolean submit(String id, String viewer, String bid, Runnable run, Runnable expired) {
        if (seen.contains(id)) return true;
        Deque<Job> queue = queues.get(viewer);
        if (closed || waiting >= settings.queued() || queue != null && queue.size() >= settings.viewerQueue()) {
            rejected.increment();
            return false;
        }
        seen.add(id);
        if (queue == null) {
            queue = new ArrayDeque<>();
            queues.put(viewer, queue);
            ring.addLast(viewer);
        }
        queue.addLast(new Job(id, viewer, bid, clock.getAsLong(), run, expired));
        waiting++;
        dispatch();
        return true;
    }

    private void dispatch() {
        int remaining = ring.size();
        while (!closed && active < settings.workers() && remaining-- > 0) {
            String viewer = ring.removeFirst();
            Deque<Job> queue = queues.get(viewer);
            Job job = queue.getFirst();
            boolean eligible =
                viewers.getOrDefault(viewer, 0) < settings.perViewer() &&
                (settings.perBid() == 0 || bids.getOrDefault(job.bid(), 0) < settings.perBid());
            if (eligible) {
                queue.removeFirst();
                waiting--;
                active++;
                viewers.merge(viewer, 1, Integer::sum);
                bids.merge(job.bid(), 1, Integer::sum);
                executor.execute(() -> evaluate(job));
            }
            if (queue.isEmpty()) queues.remove(viewer); else ring.addLast(viewer);
            if (eligible) remaining = ring.size();
        }
    }

    private void evaluate(Job job) {
        try {
            long delay = clock.getAsLong() - job.queued();
            wait.add(delay);
            if (delay >= TimeUnit.MILLISECONDS.toNanos(settings.waitMs())) {
                timedOut.increment();
                job.expired().run();
            } else job.run().run();
        } catch (RuntimeException e) {
            failed.increment();
        } finally {
            latency.add(clock.getAsLong() - job.queued());
            synchronized (this) {
                active--;
                seen.remove(job.id());
                finished.increment();
                viewers.compute(job.viewer(), (k, v) -> v == 1 ? null : v - 1);
                bids.compute(job.bid(), (k, v) -> v == 1 ? null : v - 1);
                dispatch();
            }
        }
    }

    /** Reap FIFO heads even when all workers are busy. Run refusal callbacks outside the monitor. */
    public void expire() {
        List<Job> elapsed = new ArrayList<>();
        synchronized (this) {
            if (waiting == 0) return;
            long now = clock.getAsLong(), timeout = TimeUnit.MILLISECONDS.toNanos(settings.waitMs());
            for (Iterator<String> it = ring.iterator(); it.hasNext();) {
                String viewer = it.next();
                Deque<Job> queue = queues.get(viewer);
                while (!queue.isEmpty() && now - queue.getFirst().queued() >= timeout) {
                    Job job = queue.removeFirst();
                    seen.remove(job.id());
                    waiting--;
                    wait.add(now - job.queued());
                    elapsed.add(job);
                }
                if (queue.isEmpty()) {
                    it.remove();
                    queues.remove(viewer);
                }
            }
            if (!elapsed.isEmpty()) dispatch();
        }
        timedOut.add(elapsed.size());
        for (Job job : elapsed) try {
            job.expired().run();
        } catch (RuntimeException error) {
            failed.increment();
        }
    }

    public synchronized int queued() {
        return waiting;
    }

    public synchronized int active() {
        return active;
    }

    public void close() {
        synchronized (this) {
            closed = true;
            rejected.add(waiting);
            waiting = 0;
            queues.clear();
            ring.clear();
            seen.clear();
            executor.shutdown();
        }
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) executor.shutdownNow();
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
