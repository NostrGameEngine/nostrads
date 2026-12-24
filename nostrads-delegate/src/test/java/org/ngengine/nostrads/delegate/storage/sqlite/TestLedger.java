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
import org.ngengine.nostrads.delegate.Settings;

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
}
