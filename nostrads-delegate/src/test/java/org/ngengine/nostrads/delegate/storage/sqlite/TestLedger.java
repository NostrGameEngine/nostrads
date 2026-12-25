/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.delegate.storage.sqlite;

import static org.junit.Assert.*;
import static org.ngengine.nostrads.client.services.delegate.SettlementRepository.Decision.*;
import static org.ngengine.nostrads.delegate.storage.sqlite.Database.*;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import org.ngengine.nostr4j.event.SignedNostrEvent;
import org.ngengine.nostr4j.signer.NostrKeyPairSigner;
import org.ngengine.nostrads.delegate.Settings;
import org.ngengine.nostrads.protocol.BidPerformance;

public class TestLedger {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private Database db;
    private Bids bids;
    private Ledger ledger;
    private Outbox out;
    private long time = 100000;
    private final Ledger.Terms terms = new Ledger.Terms(100, 2, 10, 122, 1, 3600, "collector");

    private Path path() {
        return temp.getRoot().toPath().resolve("test.sqlite");
    }

    private void open(int cap) throws Exception {
        if (db != null) db.close();
        db = new Database(path(), "owner");
        bids =
            new Bids(
                db,
                Settings.from(Map.of("maxCreatives", cap)),
                new Clock() {
                    public ZoneId getZone() {
                        return ZoneOffset.UTC;
                    }

                    public Clock withZone(ZoneId zone) {
                        return this;
                    }

                    public Instant instant() {
                        return Instant.ofEpochSecond(time);
                    }
                }
            );
        out = new Outbox(bids, List.of("one", "two"));
        ledger = new Ledger(bids, out);
    }

    private Bids.Result add(String id, String slot) throws Exception {
        return db.write(c -> bids.record(c, id, "author", slot, null, time, time + 300000, "raw", false));
    }

    @Before
    public void setup() throws Exception {
        open(0);
        add("bid", "slot");
    }

    @After
    public void cleanup() throws Exception {
        db.close();
    }

    private void accept(String id, boolean confirmation) throws Exception {
        assertTrue(
            ledger.accept(
                new Ledger.Offer(id, "bid", "viewer", "app", time + 150000, "event", "dest", confirmation, 0),
                new Ledger.Reply("accept" + id, "raw"),
                terms
            )
        );
    }

    private long value(String column) throws Exception {
        return db.read(c ->
            number(c, "SELECT " + column + " FROM budget_windows WHERE counter='budget' AND window_start=100000")
        );
    }

    @Test
    public void conversionSurvivesRestartWithoutExtendingOrHoldingFunds() throws Exception {
        accept("never-clicked", true);
        accept("clicked", true);
        long period = Duration.ofDays(3).getSeconds();
        long deadline = time + period;
        assertEquals(WAITING, ledger.click("clicked", "viewer", "signed", period));
        assertEquals(deadline, ledger.find("clicked").expires());
        time += Duration.ofDays(2).getSeconds();
        open(0);
        bids.expire();
        assertEquals(EXPIRED, ledger.click("never-clicked", "viewer", "signed", period));
        assertEquals(WAITING, ledger.click("clicked", "viewer", "duplicate", period));
        assertEquals(deadline, ledger.find("clicked").expires());
        assertTrue(ledger.work(false).isEmpty());
        assertEquals(0L, (long) db.read(c -> number(c, "SELECT count(*) FROM reservations")));
        assertEquals(RESERVED, ledger.confirm("clicked", "bid"));
        assertEquals(DUPLICATE, ledger.confirm("clicked", "bid"));
        assertEquals(1, ledger.work(false).size());
    }

    @Test
    public void onlyCompletedWindowsCountAndExpiryIsIdempotent() throws Exception {
        accept("clicked", true);
        accept("untouched", true);
        accept("capped", true);
        ledger.click("clicked", "viewer", "signed", 86400);
        ledger.click("capped", "viewer", "signed", 7 * 86400);
        assertEquals(time + 300000, ledger.find("capped").expires());
        ledger.bail("clicked", "viewer");
        time += 86401;
        bids.expire();
        bids.expire();
        assertEquals(EXPIRED, ledger.confirm("clicked", "bid"));
        assertEquals(1L, (long) db.read(c -> number(c, "SELECT sum(attempts) FROM interaction_counts WHERE viewer='viewer'")));
        assertTrue(ledger.work(false).isEmpty());
        time += 48 * 3600 - 1;
        bids.expire();
        assertEquals(2L, (long) db.read(c -> number(c, "SELECT count(*) FROM interaction_counts")));
        time += 600;
        bids.expire();
        assertEquals(0L, (long) db.read(c -> number(c, "SELECT count(*) FROM interaction_counts")));
    }

    @Test
    public void bidExpiryCountsOnlyClaimedUnconfirmedInteractionsOnce() throws Exception {
        accept("at-limit", true);
        accept("idle", true);
        ledger.click("at-limit", "viewer", "signed", 7 * 86400);
        time += 300001;
        bids.expire();
        bids.expire();
        assertEquals(1L, (long) db.read(c -> number(c, "SELECT sum(attempts) FROM interaction_counts WHERE viewer='viewer'")));
        assertEquals(1L, (long) db.read(c -> number(c, "SELECT sum(attempts) FROM interaction_counts WHERE viewer=''")));
    }

    @Test
    public void clientWorkRequiresPeersAndExpires() throws Exception {
        db.write(c -> {
            for (int i = 0; i < 30; i++) {
                Interactions.record(c, "bid", "peer" + (i % 6), time, true);
                Interactions.record(c, "bid", "outlier", time, false);
            }
            return null;
        });
        assertEquals(0, ledger.paymentDifficulty("bid", "outlier"));
        time += 600;
        int bits = ledger.paymentDifficulty("bid", "outlier");
        assertTrue(bits >= 6 && bits <= 12);
        assertEquals(0, ledger.paymentDifficulty("bid", "peer1"));
        assertEquals(0, ledger.paymentDifficulty("other", "outlier"));
        assertFalse(ledger.coolingDown("bid"));
        time += 3600;
        assertEquals(0, ledger.paymentDifficulty("bid", "outlier"));
    }

    @Test
    public void silentCreativeRecoversWithoutAProbeOrNewRevision() throws Exception {
        db.write(c -> {
            for (int i = 0; i < 5000; i++) {
                Interactions.record(c, "bid", "viewer" + (i % 1000), time, false);
                Interactions.record(c, "single", "one", time, false);
                if (i < 1000) Interactions.record(c, "rare", "viewer" + i, time, false);
            }
            return null;
        });
        assertFalse(ledger.coolingDown("bid"));
        time += 600;
        open(0);
        assertTrue(ledger.coolingDown("bid"));
        assertFalse(ledger.coolingDown("single"));
        assertFalse(ledger.coolingDown("rare"));
        assertEquals(0, ledger.paymentDifficulty("bid", "viewer1"));
        time += 3600;
        assertFalse(ledger.coolingDown("bid"));
    }

    @Test
    public void reportsGroupRevisionsAndSeparateAdvertisers() throws Exception {
        org.ngengine.nostr4j.signer.NostrKeyPairSigner signer = org.ngengine.nostr4j.signer.NostrKeyPairSigner.generate();
        String author = signer.getPublicKey().await().asHex();
        db.write(c -> {
            for (String bid : List.of("first", "edit", "other")) {
                bids.record(
                    c,
                    bid,
                    author,
                    bid.equals("other") ? "second" : "stable",
                    null,
                    time++,
                    time + 86400,
                    "raw",
                    false
                );
                for (int i = 0; i < 12; i++) {
                    Interactions.record(c, bid, "user" + i, time, true);
                    Interactions.settle(c, bid, "user" + i, time, !bid.equals("other"));
                }
            }
            return null;
        });
        db.write(c -> {
            for (int i = 0; i < 1000; i++) Interactions.record(c, "bid", "same-viewer", time, false);
            return null;
        });
        PerformancePublisher publisher = new PerformancePublisher(out, signer);
        publisher.tick();
        assertTrue(out.due().isEmpty());
        time += 600;
        publisher.tick();
        new PerformancePublisher(out, signer).tick();
        java.util.Map<String, Integer> scores = new java.util.HashMap<>();
        assertEquals(4, out.due().size());
        for (Outbox.Delivery item : out.due()) {
            assertTrue(out.current(item));
            org.ngengine.nostr4j.event.SignedNostrEvent label = org.ngengine.nostr4j.event.SignedNostrEvent.fromJSON(
                item.event()
            );
            org.ngengine.nostrads.protocol.BidPerformance report = org.ngengine.nostrads.protocol.BidPerformance.parse(
                label,
                time
            );
            assertNotNull(report);
            scores.put(report.target(), report.score());
            assertFalse(item.event().contains("user"));
        }
        assertEquals(2, scores.size());
        assertTrue(scores.get("30100:" + author + ":stable") > scores.get(author));
        time += 1200;
        bids.expire();
        assertTrue(out.due().isEmpty());
    }

    @Test
    public void quota() throws Exception {
        for (int i = 1; i < 9; i++) add("b" + i, "d" + i);
        open(10);
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Bids.Result>> results = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                String key = "new" + i;
                results.add(threads.submit(() -> add(key, key)));
            }
            int accepted = 0;
            for (Future<Bids.Result> result : results) if (result.get() == Bids.Result.ACTIVE) accepted++;
            assertEquals(1, accepted);
        }
        time++;
        assertEquals(Bids.Result.ACTIVE, add("replacement", "slot"));
        assertEquals(10, bids.active());
        assertNull(bids.event("bid", true));
        open(3);
        time++;
        assertEquals(Bids.Result.ACTIVE, add("again", "slot"));
        assertEquals(Bids.Result.FULL, add("denied", "new-slot"));
        assertEquals(10, bids.active());
        open(0);
        for (int i = 0; i < 70; i++) add("other" + i, "more" + i);
        assertEquals(80, bids.active());
    }

    @Test
    public void recovery() throws Exception {
        accept("a", true);
        accept("b", true);
        assertEquals(WAITING, ledger.confirm("a", "bid"));
        assertEquals(WAITING, ledger.click("b", "viewer", "request"));
        assertTrue(ledger.work(false).isEmpty());
        open(0);
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> first = threads.submit(() -> ledger.click("a", "viewer", "request"));
            Future<?> second = threads.submit(() -> ledger.confirm("b", "bid"));
            assertEquals(Set.of(RESERVED, OUT_OF_BUDGET), Set.of(first.get(), second.get()));
        }
        assertEquals(DUPLICATE, ledger.confirm("b", "bid"));
        assertEquals(122, value("held"));
        Ledger.Leg leg = ledger.work(false).getFirst();
        assertTrue(ledger.begin(leg, "hash", "req"));
        open(0);
        assertTrue(ledger.work(false).isEmpty());
        assertEquals("hash", ledger.work(true).getFirst().hash());
        assertFalse(ledger.begin(leg, "hash", "req"));
        ledger.finish(leg, Ledger.Outcome.SUCCEEDED, 3L, new Ledger.Reply("paid", "raw"));
        Ledger.Leg fee = ledger.work(false).getFirst();
        assertTrue(ledger.begin(fee, "second", "req2"));
        ledger.finish(fee, Ledger.Outcome.SUCCEEDED, 4L, null);
        assertEquals(1L, (long) db.read(c -> number(c, "SELECT sum(paid) FROM interaction_counts")));
        assertEquals(1L, (long) db.read(c -> number(c, "SELECT sum(failed) FROM interaction_counts")));
        assertEquals(109, value("spent"));
        assertEquals(0, value("held"));
        assertEquals(PAYOUT_LIMIT, ledger.available("bid", new Ledger.Terms(1, 0, 0, 122, 1, 3600, null)));
    }

    @Test
    public void missingFeeAndFailedCommission() throws Exception {
        accept("a", false);
        ledger.click("a", "viewer", "req");
        Ledger.Leg leg = ledger.work(false).getFirst();
        assertTrue(ledger.begin(leg, "hash", "request"));
        ledger.finish(leg, Ledger.Outcome.SUCCEEDED, null, null);
        assertEquals(22, value("held"));
        ledger.finish(ledger.work(false).getFirst(), Ledger.Outcome.FAILED, null, null);
        assertEquals(10, value("held"));
        ledger.finish(leg, Ledger.Outcome.SUCCEEDED, 14L, null);
        assertEquals(1L, (long) db.read(c -> number(c, "SELECT sum(paid) FROM interaction_counts")));
        assertEquals(0L, (long) db.read(c -> number(c, "SELECT sum(failed) FROM interaction_counts")));
        assertEquals(114, value("spent"));
        assertEquals(0, value("held"));
    }

    @Test
    public void originalWindowsAndOvershoot() throws Exception {
        accept("a", false);
        accept("b", false);
        ledger.click("a", "viewer", "req");
        Ledger.Leg leg = ledger.work(false).getFirst();
        ledger.begin(leg, "h1", "request");
        time += 86401;
        assertEquals(RESERVED, ledger.click("b", "viewer", "req2"));
        ledger.finish(leg, Ledger.Outcome.FAILED, null, null);
        assertEquals(0, value("held"));
        assertEquals(OUT_OF_BUDGET, ledger.available("bid", terms));
        for (long fee : List.of(14L, 12L)) {
            leg = ledger.work(false).getFirst();
            assertTrue(ledger.begin(leg, "hash" + fee, "req" + fee));
            ledger.finish(leg, Ledger.Outcome.SUCCEEDED, fee, null);
        }
        assertEquals(128L, (long) db.read(c -> number(c, "SELECT sum(spent) FROM budget_windows WHERE counter='budget'")));
    }

    @Test
    public void spendingFollowsTheCreativeAcrossRevisions() throws Exception {
        accept("a", false);
        assertEquals(RESERVED, ledger.click("a", "viewer", "req"));
        Ledger.Leg leg = ledger.work(false).getFirst();
        assertTrue(ledger.begin(leg, "hash", "request"));
        time++;
        assertEquals(Bids.Result.ACTIVE, add("new", "slot"));
        assertEquals(OUT_OF_BUDGET, ledger.available("new", terms));
        ledger.finish(leg, Ledger.Outcome.SUCCEEDED, 10L, null);
        assertEquals(OUT_OF_BUDGET, ledger.available("new", terms));
        assertEquals(Bids.Result.ACTIVE, add("other", "other-slot"));
        assertEquals(WAITING, ledger.available("other", terms));
        open(0);
        assertEquals(OUT_OF_BUDGET, ledger.available("new", terms));
        time += 86400;
        assertEquals(WAITING, ledger.available("new", terms));
    }

    @Test
    public void cancellationAndVolume() throws Exception {
        assertThrows(Exception.class, () -> new Database(path(), "owner"));
        accept("a", true);
        assertThrows(Exception.class, () -> ledger.click("a", "wrong", "req"));
        Outbox.Delivery delivery = out.due().getFirst();
        assertTrue(out.current(delivery));
        db.write(c -> {
            bids.cancel(c, "author", "e", "bid", time, "del");
            return null;
        });
        assertFalse(out.current(delivery));
        assertEquals(EXPIRED, ledger.confirm("a", "bid"));
        assertEquals(Bids.Result.INACTIVE, add("bid", "slot"));
        db.close();
        assertThrows(Exception.class, () -> new Database(path(), "other"));
    }

    @Test
    public void decaysPastWindowsAndPublishesOnlyResolvedRecentOutcomes() throws Exception {
        NostrKeyPairSigner signer = NostrKeyPairSigner.generate();
        String key = signer.getPublicKey().await().asHex();
        db.write(c -> {
            bids.record(c, "history", key, "stable", null, time, time + 300000, "raw", false);
            for (int i = 0; i < 40; i++) {
                String viewer = "previous" + i;
                Interactions.record(c, "history", viewer, time - 10800, true);
                Interactions.settle(c, "history", viewer, time - 10800, true);
                Interactions.record(c, "history", viewer, time + 3600, true);
                Interactions.record(c, "history", viewer, time - 48 * 3600, false);
            }
            for (int i = 0; i < 25; i++) {
                Interactions.record(c, "history", "current" + i, time, i >= 10);
                if (i >= 10 && i < 20) Interactions.settle(c, "history", "current" + i, time, true);
            }
            return null;
        });
        time += 600;
        open(0);
        bids.expire();
        PerformancePublisher publisher = new PerformancePublisher(out, signer);
        publisher.tick();
        assertEquals(4, out.due().size());
        for (Outbox.Delivery item : out.due()) {
            BidPerformance report = BidPerformance.parse(SignedNostrEvent.fromJSON(item.event()), time);
            assertNotNull(report);
            assertEquals(5000, report.outcome());
            assertEquals(20, report.outcomeSample());
            assertEquals(20, report.sample());
            assertEquals((int) (10000 * (36.0 / 47) * (32.0 / 34)), report.score());
        }
        time += 48 * 3600;
        bids.expire();
        publisher.tick();
        assertTrue(out.due().isEmpty());
    }
}
