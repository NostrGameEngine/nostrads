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

import java.sql.*;
import java.util.*;
import org.ngengine.nostrads.client.services.delegate.SettlementRepository;

/** Atomic acceptance, two independent click signals and durable, individually reconciled payment legs. */
public final class Ledger implements SettlementRepository {

    public record Terms(long amount, long fee, long routing, long budget, long payouts, long interval, String collector) {
        public Terms {
            if (
                amount <= 0 ||
                fee < 0 ||
                routing < 0 ||
                budget < 0 ||
                payouts < 1 ||
                interval < 1 ||
                fee > 0 &&
                collector == null
            ) throw new IllegalArgumentException("Invalid bid terms");
        }
        public long total() {
            return Math.addExact(Math.addExact(amount, fee), Math.multiplyExact(routing, fee > 0 ? 2 : 1));
        }
    }

    public record Reply(String id, String json) {}

    public record Offer(
        String id,
        String bid,
        String viewer,
        String app,
        long expires,
        String event,
        String destination,
        boolean confirmation,
        int penalty
    ) {}

    public record Leg(
        String offer,
        String bid,
        String name,
        long amount,
        long routing,
        String destination,
        String hash,
        long expires
    ) {}

    public enum Outcome {
        SUCCEEDED,
        FAILED,
        UNKNOWN,
    }

    private final Bids bids;
    private final Database db;
    private final Outbox outbox;

    public Ledger(Bids bids, Outbox outbox) throws Exception {
        this.bids = bids;
        this.db = bids.db;
        this.outbox = outbox;
        recoverInterrupted();
    }

    public void recoverInterrupted() throws Exception {
        // A request may have left the process just before power loss. Never retry that send.
        db.write(c -> {
            update(c, "UPDATE payments SET state='UNKNOWN' WHERE state='IN_FLIGHT'");
            update(
                c,
                "UPDATE reservations SET state='UNKNOWN' WHERE offer_id IN (SELECT offer_id FROM payments WHERE state='UNKNOWN')"
            );
            update(
                c,
                "UPDATE offers SET state='UNKNOWN' WHERE offer_id IN (SELECT offer_id FROM payments WHERE state='UNKNOWN')"
            );
            return null;
        });
    }

    public int paymentDifficulty(String bid, String viewer) throws Exception {
        return db.read(c -> Interactions.required(c, bid, viewer, bids.now()));
    }

    // Keep holds on the revision that owns each payment leg, but authorize against
    // all revisions of the same advertiser's creative inside this transaction.
    private static final String COORDINATE_WINDOWS =
        " FROM bids origin JOIN bids b ON b.author=origin.author AND b.d=origin.d " +
        "JOIN budget_windows w ON w.bid_id=b.bid_id WHERE origin.bid_id=? AND w.counter=? ";

    private long start(Connection c, String bid, String counter) throws SQLException {
        return number(c, "SELECT COALESCE(MAX(w.window_start),0)" + COORDINATE_WINDOWS, bid, counter);
    }

    private boolean fits(
        Connection c,
        String bid,
        String counter,
        long start,
        long duration,
        long limit,
        long amount,
        long now
    ) throws SQLException {
        if (amount > limit) return false;
        if (start == 0 || now - start >= duration) return true;
        return (
            number(
                c,
                "SELECT COALESCE(SUM(w.held+w.spent),0)" + COORDINATE_WINDOWS + "AND w.window_start=?",
                bid,
                counter,
                start
            ) <=
            limit -
            amount
        );
    }

    public Decision available(String bid, Terms terms) throws Exception {
        return db.read(c -> available(c, bid, terms, bids.now()));
    }

    private Decision available(Connection c, String bid, Terms terms, long now) throws SQLException {
        if (!Bids.isActive(c, bid, now)) return Decision.EXPIRED;
        if (
            !fits(c, bid, "budget", start(c, bid, "budget"), 86400, terms.budget, terms.total(), now)
        ) return Decision.OUT_OF_BUDGET;
        if (
            !fits(c, bid, "payouts", start(c, bid, "payouts"), terms.interval, terms.payouts, 1, now)
        ) return Decision.PAYOUT_LIMIT;
        return Decision.WAITING;
    }

    public boolean accept(Offer o, Reply reply, Terms terms) throws Exception {
        return insertOffer(o, Objects.requireNonNull(reply), terms);
    }

    boolean insertOffer(Offer o, Reply reply, Terms terms) throws Exception {
        return db.write(c -> {
            long now = bids.now();
            if (
                o.expires <= now ||
                (reply != null && available(c, o.bid, terms, now) != Decision.WAITING) ||
                !Bids.isActive(c, o.bid, now) ||
                o.expires > number(c, "SELECT expires_at FROM bids WHERE bid_id=?", o.bid)
            ) return false;
            if (
                number(c, "SELECT EXISTS(SELECT 1 FROM legacy_reviews WHERE offer_id=?)", o.id) == 1 ||
                number(c, "SELECT waiting FROM instance") >= bids.settings.maxWaiting()
            ) return false;
            if (
                update(
                    c,
                    "INSERT OR IGNORE INTO offers(offer_id,bid_id,viewer,app,expires_at,state,event,destination,confirmation_required,penalty) VALUES(?,?,?,?,?,'WAITING',?,?,?,?)",
                    o.id,
                    o.bid,
                    o.viewer,
                    o.app,
                    o.expires,
                    o.event,
                    o.destination,
                    o.confirmation ? 1 : 0,
                    o.penalty
                ) !=
                1
            ) return false;
            update(c, "UPDATE instance SET waiting=waiting+1");
            // Prices are frozen at acceptance. The wallet credential remains in the original encrypted D tag.
            update(
                c,
                "INSERT INTO terms VALUES(?,?,?,?,?,?,?,?)",
                o.id,
                terms.amount,
                terms.fee,
                terms.routing,
                terms.budget,
                terms.payouts,
                terms.interval,
                terms.collector
            );
            if (reply != null) outbox.append(c, reply.id, "accept", o.id, reply.json, o.expires, null, outbox.relays);
            return true;
        });
    }

    private static Offer offer(Connection c, String id) throws Exception {
        return rows(
            c,
            "SELECT offer_id,bid_id,viewer,app,expires_at,event,destination,confirmation_required,penalty FROM offers WHERE offer_id=?",
            r ->
                new Offer(
                    r.getString(1),
                    r.getString(2),
                    r.getString(3),
                    r.getString(4),
                    r.getLong(5),
                    r.getString(6),
                    r.getString(7),
                    r.getBoolean(8),
                    r.getInt(9)
                ),
            id
        )
            .stream()
            .findFirst()
            .orElse(null);
    }

    public Offer find(String id) throws Exception {
        return db.read(c -> offer(c, id));
    }

    public boolean coolingDown(String bid) throws Exception {
        return db.read(c -> Interactions.coolingDown(c, bid, bids.now()));
    }

    public void bail(String id, String viewer) throws Exception {
        db.write(c -> {
            if (
                update(
                    c,
                    "UPDATE offers SET state='BAILED' WHERE offer_id=? AND viewer=? AND state='WAITING' AND payment_requested_at IS NULL",
                    id,
                    viewer
                ) >
                0
            ) update(c, "UPDATE instance SET waiting=waiting-1");
            return null;
        });
    }

    public Decision click(String id, String viewer, String signed) throws Exception {
        return click(id, viewer, signed, 0);
    }

    /** Only the first request can move an unexpired hold to a conversion window. */
    public Decision click(String id, String viewer, String signed, long conversionSeconds) throws Exception {
        return signal(id, viewer, signed, null, conversionSeconds);
    }

    public Decision confirm(String id, String bid) throws Exception {
        return signal(id, null, null, bid, 0);
    }

    private Decision signal(String id, String viewer, String request, String bid, long conversionSeconds) throws Exception {
        return db.write(c -> {
            long now = bids.now();
            Offer o = offer(c, id);
            if (o == null || o.expires <= now || !Bids.isActive(c, o.bid, now)) return Decision.EXPIRED;
            if (request != null) {
                if (!o.viewer.equals(viewer)) throw new IllegalArgumentException("Wrong viewer");
                long deadline = o.expires;
                if (o.confirmation && conversionSeconds > 0) {
                    deadline =
                        Math.min(
                            Math.addExact(now, conversionSeconds),
                            number(c, "SELECT expires_at FROM bids WHERE bid_id=?", o.bid)
                        );
                }
                if (
                    update(
                        c,
                        "UPDATE offers SET payment_requested_at=?,request=?,expires_at=? WHERE offer_id=? AND state='WAITING' AND payment_requested_at IS NULL",
                        now,
                        request,
                        deadline,
                        id
                    ) >
                    0
                ) update(c, "UPDATE outbox SET state='OBSOLETE' WHERE kind='accept' AND reference=?", id);
            } else {
                if (!o.confirmation || !o.bid.equals(bid)) throw new IllegalArgumentException("Wrong campaign");
                update(
                    c,
                    "UPDATE offers SET confirmed_at=? WHERE offer_id=? AND state='WAITING' AND confirmed_at IS NULL",
                    now,
                    id
                );
            }
            return claim(c, id, now);
        });
    }

    public Decision tryClaimSettlement(String id) throws Exception {
        return db.write(c -> claim(c, id, bids.now()));
    }

    private long reserve(Connection c, String bid, String counter, long duration, long limit, long amount, long now)
        throws Exception {
        long start = start(c, bid, counter);
        if (start == 0 || now - start >= duration) start = now;
        update(
            c,
            "INSERT INTO budget_windows VALUES(?,?,?,?,?,?,0) ON CONFLICT DO UPDATE SET held=held+excluded.held,ceiling=excluded.ceiling,duration=excluded.duration",
            bid,
            counter,
            start,
            duration,
            limit,
            amount
        );
        return start;
    }

    private Decision claim(Connection c, String id, long now) throws Exception {
        if (!"WAITING".equals(string(c, "SELECT state FROM offers WHERE offer_id=?", id))) return Decision.DUPLICATE;
        Offer o = offer(c, id);
        if (o.expires <= now || !Bids.isActive(c, o.bid, now)) return Decision.EXPIRED;
        if (
            number(
                c,
                "SELECT payment_requested_at IS NOT NULL AND (confirmation_required=0 OR confirmed_at IS NOT NULL) FROM offers WHERE offer_id=?",
                id
            ) ==
            0
        ) return Decision.WAITING;
        Terms t = rows(
            c,
            "SELECT amount,fee,routing,budget,payouts,interval,collector FROM terms WHERE offer_id=?",
            r -> new Terms(r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getLong(5), r.getLong(6), r.getString(7)),
            id
        )
            .getFirst();
        Decision decision = available(c, o.bid, t, now);
        update(c, "UPDATE outbox SET state='OBSOLETE' WHERE kind='accept' AND reference=?", id);
        if (
            update(
                c,
                "UPDATE offers SET state=? WHERE offer_id=? AND state='WAITING'",
                decision == Decision.WAITING ? "RESERVED" : decision.name(),
                id
            ) !=
            1
        ) return Decision.DUPLICATE;
        update(c, "UPDATE instance SET waiting=waiting-1");
        Interactions.record(c, o.bid, o.viewer, o.expires, true);
        if (decision != Decision.WAITING) {
            Interactions.settle(c, o.bid, o.viewer, o.expires, false);
            return decision;
        }
        long budget = reserve(c, o.bid, "budget", 86400, t.budget, t.total(), now);
        long payouts = reserve(c, o.bid, "payouts", t.interval, t.payouts, 1, now);
        update(
            c,
            "INSERT INTO reservations VALUES(?,?,?,?,?,?,'RESERVED')",
            id,
            budget,
            payouts,
            t.total(),
            t.routing,
            t.collector
        );
        update(
            c,
            "INSERT INTO payments(offer_id,leg,amount,state,updated_at) VALUES(?,'publisher',?,'RESERVED',?)",
            id,
            t.amount,
            now
        );
        if (t.fee > 0) update(
            c,
            "INSERT INTO payments(offer_id,leg,amount,state,updated_at) VALUES(?,'delegate_fee',?,'BLOCKED',?)",
            id,
            t.fee,
            now
        );
        return Decision.RESERVED;
    }

    public List<String> ready() throws Exception {
        return db.read(c ->
            rows(
                c,
                "SELECT offer_id FROM offers INDEXED BY offer_ready WHERE state='WAITING' AND expires_at>? AND payment_requested_at IS NOT NULL AND (confirmation_required=0 OR confirmed_at IS NOT NULL) LIMIT 128",
                r -> r.getString(1),
                bids.now()
            )
        );
    }

    public List<Leg> work(boolean reconcile) throws Exception {
        return db.read(c ->
            rows(
                c,
                "SELECT p.offer_id,o.bid_id,p.leg,p.amount,r.routing,CASE WHEN p.leg='publisher' THEN o.destination ELSE r.collector END,p.hash,o.expires_at FROM payments p JOIN reservations r ON r.offer_id=p.offer_id JOIN offers o ON o.offer_id=p.offer_id WHERE p.state IN (" +
                (reconcile ? "'UNKNOWN','FEE_PENDING'" : "'RESERVED'") +
                ") AND p.next_attempt_at<=? ORDER BY p.updated_at LIMIT 128",
                r ->
                    new Leg(
                        r.getString(1),
                        r.getString(2),
                        r.getString(3),
                        r.getLong(4),
                        r.getLong(5),
                        r.getString(6),
                        r.getString(7),
                        r.getLong(8)
                    ),
                bids.now()
            )
        );
    }

    public void defer(Leg leg, int seconds) throws Exception {
        db.write(c ->
            update(
                c,
                "UPDATE payments SET next_attempt_at=? WHERE offer_id=? AND leg=?",
                bids.now() + seconds,
                leg.offer,
                leg.name
            )
        );
    }

    /** Called with the actual signed NWC request ID immediately before the pool sends it. */
    public boolean begin(Leg leg, String hash, String requestId) throws Exception {
        return db.write(c -> {
            if (!Bids.isActive(c, leg.bid, bids.now()) || leg.expires <= bids.now()) return false;
            return (
                update(
                    c,
                    "UPDATE payments SET hash=?,request_id=?,state='IN_FLIGHT',updated_at=? WHERE offer_id=? AND leg=? AND state='RESERVED' AND amount=?",
                    hash,
                    requestId,
                    bids.now(),
                    leg.offer,
                    leg.name,
                    leg.amount
                ) ==
                1
            );
        });
    }

    private static void adjust(Connection c, String bid, String counter, long window, long release, long charge)
        throws SQLException {
        if (
            update(
                c,
                "UPDATE budget_windows SET held=held-?,spent=spent+? WHERE bid_id=? AND counter=? AND window_start=?",
                release,
                charge,
                bid,
                counter,
                window
            ) !=
            1
        ) throw new SQLException("Missing original window");
    }

    public void finish(Leg leg, Outcome outcome, Long fee, Reply response) throws Exception {
        db.write(c -> {
            String id = leg.offer;
            String before = string(c, "SELECT state FROM payments WHERE offer_id=? AND leg=?", id, leg.name);
            if (!Set.of("UNKNOWN", "IN_FLIGHT", "RESERVED", "FEE_PENDING").contains(before)) return null;
            boolean routingOnly = before.equals("FEE_PENDING");
            if (routingOnly && (outcome != Outcome.SUCCEEDED || fee == null)) return null;
            if (before.equals("RESERVED") && outcome != Outcome.FAILED) throw new IllegalStateException("Unsent payment");
            if (fee != null && fee < 0) throw new IllegalArgumentException("Negative fee");
            boolean publisher = leg.name.equals("publisher"), paid = outcome == Outcome.SUCCEEDED;
            String state = paid && fee == null ? "FEE_PENDING" : outcome.name();
            update(
                c,
                "UPDATE payments SET state=?,fee=?,updated_at=?,next_attempt_at=? WHERE offer_id=? AND leg=?",
                state,
                fee,
                bids.now(),
                bids.now() + 60,
                id,
                leg.name
            );
            if (outcome != Outcome.UNKNOWN) {
                long budget = number(c, "SELECT budget_start FROM reservations WHERE offer_id=?", id);
                long release = routingOnly ? 0 : leg.amount;
                if (!paid || fee != null) release = Math.addExact(release, leg.routing);
                long charge = paid ? Math.addExact(routingOnly ? 0 : leg.amount, fee == null ? 0 : fee) : 0;
                if (publisher && !routingOnly) {
                    Interactions.settle(
                        c,
                        leg.bid,
                        string(c, "SELECT viewer FROM offers WHERE offer_id=?", id),
                        leg.expires,
                        paid
                    );
                    long payout = number(c, "SELECT payouts_start FROM reservations WHERE offer_id=?", id);
                    adjust(c, leg.bid, "payouts", payout, 1, paid ? 1 : 0);
                    if (!paid) {
                        long extra = number(c, "SELECT amount FROM payments WHERE offer_id=? AND state='BLOCKED'", id);
                        if (extra != 0) release = Math.addExact(release, Math.addExact(extra, leg.routing));
                    }
                    update(
                        c,
                        "UPDATE payments SET state=? WHERE offer_id=? AND state='BLOCKED'",
                        paid ? "RESERVED" : "FAILED",
                        id
                    );
                    if (response != null) outbox.append(
                        c,
                        response.id,
                        paid ? "payout" : "bail",
                        id,
                        response.json,
                        leg.expires,
                        null,
                        outbox.relays
                    );
                }
                adjust(c, leg.bid, "budget", budget, release, charge);
            }
            String status = string(
                c,
                "SELECT CASE WHEN sum(state IN ('UNKNOWN','IN_FLIGHT'))>0 THEN 'UNKNOWN' WHEN sum(state='RESERVED')>0 THEN 'RESERVED' WHEN sum(state='FEE_PENDING')>0 THEN 'FEE_PENDING' WHEN sum(leg='publisher' AND state='SUCCEEDED')>0 THEN 'PAID' ELSE 'FAILED' END FROM payments WHERE offer_id=?",
                id
            );
            update(c, "UPDATE reservations SET state=? WHERE offer_id=?", status, id);
            update(c, "UPDATE offers SET state=? WHERE offer_id=?", status, id);
            return null;
        });
    }

    public String statistics() throws Exception {
        return db.read(c ->
            "active=" +
            number(c, "SELECT active FROM instance") +
            " waiting=" +
            number(c, "SELECT waiting FROM instance") +
            " spentMsats=" +
            number(c, "SELECT coalesce(sum(spent),0) FROM budget_windows WHERE counter='budget'") +
            " heldMsats=" +
            number(c, "SELECT coalesce(sum(held),0) FROM budget_windows WHERE counter='budget'") +
            " quotaRejected=" +
            bids.refused +
            " visible=" +
            number(c, "SELECT visible FROM instance") +
            " outbox=" +
            number(c, "SELECT count(*) FROM outbox WHERE state='PENDING'") +
            " unknown=" +
            number(c, "SELECT count(*) FROM payments WHERE state IN ('UNKNOWN','FEE_PENDING')") +
            " " +
            db.statistics()
        );
    }
}
