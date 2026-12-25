/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.delegate;

import java.net.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.ngengine.bolt11.Bolt11NetworkType;
import org.ngengine.nostr4j.*;
import org.ngengine.nostr4j.event.*;
import org.ngengine.nostr4j.proto.NostrMessageAck;
import org.ngengine.nostr4j.signer.NostrSigner;
import org.ngengine.nostrads.*;
import org.ngengine.nostrads.delegate.storage.sqlite.*;
import org.ngengine.nostrads.security.VerifiedNostrPool;

public final class DelegateRuntime implements AutoCloseable {

    @FunctionalInterface
    interface Job {
        void run() throws Exception;
    }

    private final Database db;
    private final Bids bids;
    private final Ledger ledger;
    private final Outbox out;
    private final Profiles profiles;
    private final Negotiations protocol;
    private final Payments payments;
    private final DelegateAnnouncementService announcements;
    private final PerformancePublisher performance;
    private final Recovery recovery;
    private final VerifiedNostrPool pool = new VerifiedNostrPool();
    private final ClickConfirmationApi http;
    private final String owner;
    private final Settings settings;
    private final List<String> urls;
    private final FairScheduler scheduler;
    private final ScheduledExecutorService timer = Executors.newScheduledThreadPool(5, Thread.ofVirtual().factory());
    private final ExecutorService io = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore sends = new Semaphore(32), wallets = new Semaphore(16), signals = new Semaphore(64), revisions =
        new Semaphore(32);
    private final Set<String> running = ConcurrentHashMap.newKeySet();
    private final LongAdder failed = new LongAdder(), dropped = new LongAdder(), sent = new LongAdder();
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile boolean ready, lowDisk;
    private long refreshed;
    private final CountDownLatch stopped = new CountDownLatch(1);

    @SuppressWarnings("unchecked")
    public DelegateRuntime(Database db, Settings settings, Map<String, Object> config, NostrSigner signer, List<String> urls)
        throws Exception {
        this.db = db;
        this.settings = settings;
        this.urls = urls;
        owner = signer.getPublicKey().await().asHex();
        scheduler = new FairScheduler(settings);
        bids = new Bids(db, settings, Clock.systemUTC());
        out = new Outbox(bids, urls);
        ledger = new Ledger(bids, out);
        profiles = new Profiles(settings, urls);
        protocol =
            new Negotiations(
                config,
                signer,
                bids,
                ledger,
                out,
                profiles::destination,
                DelegateServer.moderationFilter(
                    pool,
                    (String) config.get("moderatorKey"),
                    (List<String>) config.get("moderatorRules")
                )
            );
        payments =
            new Payments(
                protocol,
                ledger,
                Bolt11NetworkType.valueOf(config.getOrDefault("invoiceNetwork", "MAINNET").toString().toUpperCase(Locale.ROOT))
            );
        recovery = new Recovery(bids, protocol, owner, pool);
        announcements = new DelegateAnnouncementService(out, signer, config);
        performance = new PerformancePublisher(out, signer);
        http =
            config.containsKey("confirmationUrl")
                ? new ClickConfirmationApi(
                    protocol,
                    new InetSocketAddress(
                        (String) config.getOrDefault("confirmationBind", "127.0.0.1"),
                        Math.toIntExact(Settings.amount(config.getOrDefault("confirmationPort", 8090)))
                    ),
                    (String) config.get("confirmationUrl")
                )
                : null;
    }

    private void safe(Job job) {
        try {
            job.run();
        } catch (Exception error) {
            failed.increment();
            if ((failed.sum() & 255) == 1 && !closed.get()) System.err.println(
                "Delegate operation failed (" + error.getClass().getSimpleName() + ")"
            );
        }
    }

    private boolean submit(Semaphore permits, String key, Job job) {
        if (closed.get()) return false;
        if (!running.add(key)) return true;
        if (!permits.tryAcquire()) {
            running.remove(key);
            return false;
        }
        try {
            io.execute(() -> {
                try {
                    safe(job);
                } finally {
                    running.remove(key);
                    permits.release();
                }
            });
            return true;
        } catch (RejectedExecutionException stopped) {
            running.remove(key);
            permits.release();
            return false;
        }
    }

    private void watch(NostrFilter filter, java.util.function.Consumer<SignedNostrEvent> handler) {
        pool
            .subscribe(filter)
            .addEventListener((sub, event, stored) -> {
                if (!closed.get() && filter.matches(event)) handler.accept(event);
            })
            .open();
    }

    private void receive(SignedNostrEvent event) {
        // VerifiedNostrPool checks the signature and the wire size before invoking a subscription.
        if (!protocol.addressed(event)) return;
        if (event.getFirstTagFirstValue("y") == null) {
            if (!submit(signals, event.getId(), () -> protocol.signal(event))) dropped.increment();
        } else if (ready) {
            Runnable overload = () -> submit(signals, "refuse" + event.getId(), () -> protocol.offer(event, true));
            if (
                lowDisk ||
                !scheduler.submit(
                    event.getId(),
                    event.getPubkey().asHex(),
                    event.getFirstTagFirstValue("d"),
                    () -> safe(() -> protocol.offer(event, false)),
                    overload
                )
            ) overload.run();
        }
    }

    private void send(Outbox.Delivery item) throws Exception {
        if (!out.current(item)) {
            out.skip(item);
            return;
        }
        boolean ack = false;
        try {
            for (NostrRelay relay : pool.getRelays()) if (relay.getUrl().equals(item.relay()) && relay.isConnected()) {
                SignedNostrEvent event = SignedNostrEvent.fromJSON(item.event());
                if (
                    !event.verify() ||
                    !event.getId().equals(item.id()) ||
                    !owner.equals(event.getPubkey().asHex()) ||
                    !out.current(item)
                ) return;
                NostrMessageAck response = Network.waitFor(relay.sendMessage(event), 6);
                ack =
                    response.getStatus() == NostrMessageAck.Status.SUCCESS &&
                    response.getRelay() == relay &&
                    item.id().equals(response.getId());
                if (ack) sent.increment();
                break;
            }
        } finally {
            out.delivered(item, ack);
        }
    }

    private void drain() throws Exception {
        if (!ready) return;
        for (Outbox.Delivery item : out.due()) if (!submit(sends, item.id() + item.relay(), () -> send(item))) break;
    }

    private void settle() throws Exception {
        if (!ready) return;
        for (String id : ledger.ready()) ledger.tryClaimSettlement(id);
        for (boolean reconcile : List.of(false, true)) for (Ledger.Leg leg : ledger.work(reconcile)) {
            if (!submit(wallets, leg.offer() + leg.name(), () -> payments.process(leg, reconcile))) break;
        }
    }

    private void sync() throws Exception {
        if (ready && System.nanoTime() - refreshed < Duration.ofMinutes(5).toNanos()) return;
        int completed = 0;
        for (String relay : urls) {
            if (closed.get()) return;
            try {
                recovery.recover(relay);
                completed++;
            } catch (Exception incomplete) {
                System.err.println("Relay recovery incomplete (" + incomplete.getClass().getSimpleName() + ")");
            }
        }
        if (completed == 0 || closed.get()) return;
        bids.expire();
        if (!ready) {
            SignedNostrEvent previous = profiles.getForAnnouncement(owner);
            announcements.start(previous);
            ready = true;
            System.out.println(
                "Delegate ready, recovered relays=" + completed + "/" + urls.size() + " active=" + bids.active()
            );
        }
        refreshed = System.nanoTime();
    }

    private void maintenance() throws Exception {
        lowDisk = db.freeBytes() < settings.minimumBytes();
        bids.expire();
        if (ready) announcements.tick();
    }

    private void stats() throws Exception {
        System.out.println(
            ledger.statistics() +
            " ready=" +
            ready +
            " lowDisk=" +
            lowDisk +
            " evaluating=" +
            scheduler.active() +
            " queued=" +
            scheduler.queued() +
            " rejected=" +
            scheduler.rejected +
            " expired=" +
            scheduler.timedOut +
            " evaluated=" +
            scheduler.finished +
            " waitUs=" +
            scheduler.wait.percentiles() +
            " evaluateUs=" +
            scheduler.latency.percentiles() +
            " " +
            profiles.statistics() +
            " " +
            protocol.statistics() +
            " " +
            payments.statistics() +
            " failures=" +
            failed +
            " dropped=" +
            dropped +
            " ack=" +
            sent +
            " nwc=" +
            payments.submitted +
            " lookup=" +
            payments.lookups +
            " routingOverruns=" +
            payments.overruns +
            " heapUsed=" +
            (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory())
        );
    }

    public void run(Map<String, Object> config) throws Exception {
        System.out.println("Delegate pubkey=" + owner + " workers=" + settings.workers());
        for (String url : urls) pool.connectRelay(new NostrRelay(url));
        Instant start = Instant.now().minusSeconds(1);
        watch(
            new NostrFilter().withKind(30100).since(start),
            e -> {
                if (!lowDisk && !submit(revisions, e.getId(), () -> protocol.revision(e))) dropped.increment();
            }
        );
        watch(
            new NostrFilter().withKind(5).since(start),
            e -> {
                if (
                    !submit(
                        revisions,
                        e.getId(),
                        () -> {
                            if (bids.knownAuthor(e.getPubkey().asHex())) bids.cancel(e);
                        }
                    )
                ) dropped.increment();
            }
        );
        watch(new NostrFilter().withKind(30101).withTag("p", owner).since(start), this::receive);
        if (config.get("moderatorKey") instanceof String key) watch(
            new NostrFilter()
                .withKind(1985)
                .withAuthor(key.startsWith("npub1") ? org.ngengine.nostr4j.keypair.NostrPublicKey.fromBech32(key).asHex() : key)
                .since(start),
            protocol::invalidate
        );
        if (http != null) http.start();
        timer.scheduleWithFixedDelay(() -> safe(scheduler::expire), 50, 50, TimeUnit.MILLISECONDS);
        timer.scheduleWithFixedDelay(() -> safe(this::maintenance), 0, 1, TimeUnit.SECONDS);
        timer.scheduleWithFixedDelay(() -> safe(() -> profiles.follow(payments::invalidate)), 5, 10, TimeUnit.SECONDS);
        timer.scheduleWithFixedDelay(() -> safe(this::sync), 1, 15, TimeUnit.SECONDS);
        timer.scheduleWithFixedDelay(() -> safe(this::drain), 0, 40, TimeUnit.MILLISECONDS);
        timer.scheduleWithFixedDelay(
            () ->
                safe(() -> {
                    if (ready && !lowDisk) performance.tick();
                }),
            10,
            30,
            TimeUnit.SECONDS
        );
        timer.scheduleWithFixedDelay(() -> safe(this::settle), 0, 150, TimeUnit.MILLISECONDS);
        if (settings.metrics()) timer.scheduleWithFixedDelay(() -> safe(this::stats), 10, 30, TimeUnit.SECONDS);
        stopped.await();
    }

    public void close() throws Exception {
        if (!closed.compareAndSet(false, true)) return;
        try {
            ready = false;
            timer.shutdownNow();
            if (http != null) http.close();
            scheduler.close();
            timer.awaitTermination(3, TimeUnit.SECONDS);
            io.shutdown();
            if (!io.awaitTermination(10, TimeUnit.SECONDS)) {
                io.shutdownNow();
                io.awaitTermination(3, TimeUnit.SECONDS);
            }
            profiles.close();
            pool.close();
            ledger.recoverInterrupted();
        } finally {
            try {
                db.close();
            } finally {
                stopped.countDown();
            }
        }
    }
}
