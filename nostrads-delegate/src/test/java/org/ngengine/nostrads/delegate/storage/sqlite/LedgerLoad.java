/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.delegate.storage.sqlite;

import static org.ngengine.nostrads.delegate.storage.sqlite.Database.*;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.ngengine.nostrads.delegate.Settings;

/**
 * Offline ledger benchmark. No sockets or wallet secrets. The clock stays inside a single
 * hold window so slow test machines exercise the same resident offer count.
 */
public final class LedgerLoad {

    private static final long NOW = 1800000000;
    private static final String BODY = "x".repeat(512);
    private static final Ledger.Terms PRICE = new Ledger.Terms(100, 2, 10, 1000000000, 10000000, 3600, "collector");

    private LedgerLoad() {}

    public static void main(String[] args) throws Exception {
        int creatives = Integer.parseInt(args[0]), preload = Integer.parseInt(args[1]), sample = Integer.parseInt(args[2]);
        int percent = Integer.parseInt(args[3]);
        if (creatives < 1 || preload < 0 || sample < 1 || percent < 0 || percent > 100) throw new IllegalArgumentException();
        Path dir = Files.createTempDirectory("ledger-load-");
        Path file = dir.resolve("load.sqlite");
        try {
            try (Database db = new Database(file, "fixture")) {
                Bids bids = new Bids(db, Settings.from(Map.of()), Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC));
                Outbox out = new Outbox(bids, List.of("fixture"));
                Ledger ledger = new Ledger(bids, out);
                for (int start = 0; start < creatives; start += 100) {
                    int first = start;
                    db.write(c -> {
                        for (int i = first; i < Math.min(first + 100, creatives); i++) bids.record(
                            c,
                            "bid" + i,
                            "author" + (i / 20),
                            "slot" + i,
                            null,
                            NOW,
                            NOW + 3600,
                            BODY,
                            false
                        );
                        return null;
                    });
                }
                long[] timings = new long[sample];
                Random random = new Random(42);
                int clicked = 0;
                long begin = 0;
                for (int i = 0; i < preload + sample; i++) {
                    if (i == preload) begin = System.nanoTime();
                    String id = "offer" + i, bid = "bid" + random.nextInt(creatives);
                    Ledger.Offer offer = new Ledger.Offer(id, bid, "viewer", "app", NOW + 900, BODY, "fixture", true, 0);
                    long t = System.nanoTime();
                    if (!ledger.accept(offer, new Ledger.Reply("accept" + i, BODY), PRICE)) throw new AssertionError(id);
                    if (i >= preload) timings[i - preload] = (System.nanoTime() - t) / 1000;
                    if (i >= preload && random.nextInt(100) < percent) {
                        ledger.confirm(id, bid);
                        ledger.click(id, "viewer", "signed");
                        for (int j = 0; j < 2; j++) {
                            Ledger.Leg leg = ledger.work(false).getFirst();
                            if (!ledger.begin(leg, id + j, "req" + id + j)) throw new AssertionError("Duplicate");
                            ledger.finish(leg, Ledger.Outcome.SUCCEEDED, 3L + j, null);
                        }
                        clicked++;
                    }
                    if (i % 128 == 127 || i == preload + sample - 1) for (Outbox.Delivery item : out.due()) out.delivered(
                        item,
                        true
                    );
                }
                long millis = (System.nanoTime() - begin) / 1000000;
                Arrays.sort(timings);
                long waiting = db.read(c -> number(c, "SELECT waiting FROM instance"));
                long spent = db.read(c -> number(c, "SELECT coalesce(sum(spent),0) FROM budget_windows WHERE counter='budget'")
                );
                if (
                    waiting != preload + sample - clicked ||
                    spent != clicked * 109L ||
                    !ledger.ready().isEmpty() ||
                    !out.due().isEmpty()
                ) throw new AssertionError(ledger.statistics());
                db.verify();
                System.out.printf(
                    Locale.ROOT,
                    "seed=42 bids=%d preload=%d sample=%d clickPct=%d paid=%d elapsedMs=%d acceptUs(p50/p95/p99)=%d/%d/%d bytes=%d %s%n",
                    creatives,
                    preload,
                    sample,
                    percent,
                    clicked,
                    millis,
                    timings[sample / 2],
                    timings[sample * 95 / 100],
                    timings[sample * 99 / 100],
                    Files.size(file),
                    ledger.statistics()
                );
            }
            try (Database reopened = new Database(file, "fixture")) {
                reopened.verify();
                if (reopened.read(c -> number(c, "SELECT count(*) FROM offers")) != sample + preload) throw new AssertionError(
                    "Lost offers"
                );
            }
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(dir.resolve(".nostrads.lock"));
            Files.deleteIfExists(dir);
        }
    }
}
