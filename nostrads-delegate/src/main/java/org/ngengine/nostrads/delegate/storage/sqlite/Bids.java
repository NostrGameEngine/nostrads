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
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.LongAdder;
import org.ngengine.nostr4j.event.SignedNostrEvent;
import org.ngengine.nostrads.delegate.Settings;
import org.ngengine.nostrads.protocol.AdBidEvent;

/** The head survives expiry, revocation and quota rejection. It must never fall back to an older revision. */
public final class Bids {

    public enum Result {
        ACTIVE,
        FULL,
        STALE,
        INACTIVE,
    }

    final Database db;
    final Settings settings;
    final Clock clock;
    public final LongAdder refused = new LongAdder();

    public Bids(Database db, Settings settings, Clock clock) throws Exception {
        this.db = db;
        this.settings = settings;
        this.clock = clock;
        db.write(c -> {
            visibility(c);
            return null;
        });
    }

    long now() {
        return clock.instant().getEpochSecond();
    }

    public long active() throws Exception {
        return db.read(c -> number(c, "SELECT active FROM instance"));
    }

    void visibility(Connection c) throws Exception {
        int visible = settings.visible(number(c, "SELECT active FROM instance")) ? 1 : 0;
        if (update(c, "UPDATE instance SET visible=?, generation=generation+1 WHERE visible<>?", visible, visible) > 0) update(
            c,
            "UPDATE outbox SET state='OBSOLETE' WHERE generation IS NOT NULL AND state='PENDING'"
        );
    }

    private void count(Connection c, String author, int change) throws Exception {
        update(c, "UPDATE instance SET active=active+?", change);
        update(c, "INSERT INTO advertiser_counts VALUES(?,0) ON CONFLICT DO NOTHING", author);
        update(c, "UPDATE advertiser_counts SET active=active+? WHERE author=?", change, author);
    }

    private void close(Connection c, String id, String state) throws Exception {
        String author = string(c, "SELECT author FROM bids WHERE bid_id=? AND state='ACTIVE'", id);
        if (author == null) return;
        update(c, "UPDATE bids SET state=? WHERE bid_id=?", state, id);
        update(c, "UPDATE bid_heads SET slot=0 WHERE bid_id=? AND author=?", id, author);
        count(c, author, -1);
        update(
            c,
            "UPDATE outbox SET state='OBSOLETE' WHERE kind='accept' AND reference IN (SELECT offer_id FROM offers WHERE bid_id=? AND state='WAITING')",
            id
        );
        int closed = update(c, "UPDATE offers SET state=? WHERE bid_id=? AND state='WAITING'", state, id);
        if (closed > 0) update(c, "UPDATE instance SET waiting=waiting-?", closed);
    }

    /** Validation and decryption happen before this transaction. Never hold a slot across network I/O. */
    public Result admit(SignedNostrEvent event, boolean eligible) throws Exception {
        String id = event.getId(), author = event.getPubkey().asHex(), d = event.getFirstTagFirstValue("d");
        if (d == null || event.getKind() != AdBidEvent.KIND) return Result.INACTIVE;
        String raw = eligible ? event.toEventJSON() : null;
        long expires = event.getExpiration() == null ? 0 : event.getExpiration().getEpochSecond();
        String campaign = event.getFirstTagFirstValue("campaign");
        long created = event.getCreatedAt().getEpochSecond();
        return db.write(c -> record(c, id, author, d, campaign, created, expires, raw, false));
    }

    Result record(
        Connection c,
        String id,
        String author,
        String d,
        String campaign,
        long created,
        long expires,
        String raw,
        boolean importing
    ) throws Exception {
        String old = string(c, "SELECT bid_id FROM bid_heads WHERE author=? AND d=?", author, d);
        if (old != null) {
            long time = number(c, "SELECT created_at FROM bid_heads WHERE author=? AND d=?", author, d);
            if (time > created || time == created && old.compareTo(id) < 0) return Result.STALE;
            if (old.equals(id) && isActive(c, id, now())) return Result.ACTIVE;
            if (
                old.equals(id) &&
                number(c, "SELECT slot FROM bid_heads WHERE author=? AND d=?", author, d) == 0 &&
                string(c, "SELECT state FROM bids WHERE bid_id=?", id) != null
            ) return Result.INACTIVE;
            close(c, old, "REPLACED");
        }
        update(c, "INSERT OR REPLACE INTO bid_heads VALUES(?,?,?,?,0)", author, d, id, created);
        boolean cancelled =
            number(
                c,
                "SELECT EXISTS(SELECT 1 FROM cancellations WHERE author=? AND created_at>=? AND ((target_type='e' AND target=?) OR (target_type='a' AND target=?)))",
                author,
                created,
                id,
                "30100:" + author + ":" + d
            ) !=
            0;
        if (raw == null || expires <= now() || cancelled) {
            visibility(c);
            return Result.INACTIVE;
        }
        if (
            !importing &&
            (
                (settings.global() > 0 && number(c, "SELECT active FROM instance") >= settings.global()) ||
                (
                    settings.advertiser() > 0 &&
                    number(c, "SELECT active FROM advertiser_counts WHERE author=?", author) >= settings.advertiser()
                )
            )
        ) {
            update(c, "INSERT INTO bids VALUES(?,?,?,?,?,?,'FULL','')", id, author, d, campaign, created, expires);
            refused.increment();
            visibility(c);
            return Result.FULL;
        }
        update(c, "INSERT INTO bids VALUES(?,?,?,?,?,?,'ACTIVE',?)", id, author, d, campaign, created, expires, raw);
        update(c, "UPDATE bid_heads SET slot=1 WHERE author=? AND d=?", author, d);
        count(c, author, 1);
        visibility(c);
        return Result.ACTIVE;
    }

    static boolean isActive(Connection c, String id, long now) throws SQLException {
        return number(c, "SELECT EXISTS(SELECT 1 FROM bids WHERE bid_id=? AND state='ACTIVE' AND expires_at>?)", id, now) == 1;
    }

    public String event(String id, boolean onlyActive) throws Exception {
        return db.read(c ->
            onlyActive
                ? string(c, "SELECT event FROM bids WHERE bid_id=? AND state='ACTIVE' AND expires_at>?", id, now())
                : string(c, "SELECT event FROM bids WHERE bid_id=?", id)
        );
    }

    public void cancel(SignedNostrEvent event) throws Exception {
        if (event.getKind() != 5 || !event.verify()) return;
        String author = event.getPubkey().asHex();
        db.write(c -> {
            for (List<String> row : event.getTagRows()) {
                if (row.size() < 2) continue;
                String type = row.get(0), target = row.get(1);
                if (
                    type.equals("e") &&
                    target.matches("[a-f0-9]{64}") ||
                    type.equals("a") &&
                    target.startsWith("30100:" + author + ":")
                ) cancel(c, author, type, target, event.getCreatedAt().getEpochSecond(), event.getId());
            }
            visibility(c);
            return null;
        });
    }

    void cancel(Connection c, String author, String type, String target, long time, String id) throws Exception {
        update(
            c,
            "INSERT INTO cancellations VALUES(?,?,?,?,?) ON CONFLICT DO UPDATE SET created_at=excluded.created_at,event_id=excluded.event_id WHERE excluded.created_at>created_at OR (excluded.created_at=created_at AND excluded.event_id<event_id)",
            author,
            type,
            target,
            time,
            id
        );
        String bid = type.equals("e")
            ? string(c, "SELECT bid_id FROM bids WHERE bid_id=? AND author=? AND created_at<=?", target, author, time)
            : string(
                c,
                "SELECT bid_id FROM bid_heads WHERE author=? AND d=? AND created_at<=?",
                author,
                target.substring(7 + author.length()),
                time
            );
        if (bid != null) close(c, bid, "CANCELLED");
    }

    public void expire() throws Exception {
        long now = now();
        db.write(c -> {
            for (String id : rows(
                c,
                "SELECT bid_id FROM bids WHERE state='ACTIVE' AND expires_at<=? LIMIT 256",
                r -> r.getString(1),
                now
            )) close(c, id, "EXPIRED");
            int expired = update(
                c,
                "UPDATE offers SET state='EXPIRED' WHERE offer_id IN (SELECT offer_id FROM offers WHERE state='WAITING' AND expires_at<=? LIMIT 512)",
                now
            );
            if (expired > 0) update(c, "UPDATE instance SET waiting=waiting-?", expired);
            update(c, "DELETE FROM outbox WHERE event_id IN (SELECT event_id FROM outbox WHERE expires_at<=? LIMIT 512)", now);
            update(
                c,
                "DELETE FROM offers WHERE offer_id IN (SELECT offer_id FROM offers WHERE state IN ('EXPIRED','CANCELLED','REPLACED','BAILED','PAYOUT_LIMIT','OUT_OF_BUDGET') AND expires_at<? LIMIT 512)",
                now - 86400
            );
            visibility(c);
            return null;
        });
    }

    public List<String> authors(String after) throws Exception {
        return db.read(c ->
            rows(
                c,
                "SELECT author FROM advertiser_counts WHERE active>0 AND author>? ORDER BY author LIMIT 64",
                r -> r.getString(1),
                after
            )
        );
    }

    public long checkpoint(String relay, String stream, long since) throws Exception {
        return db.read(c ->
            Math.max(
                since,
                number(c, "SELECT completed FROM relay_checkpoints WHERE relay=? AND stream=?", relay, stream) - 120
            )
        );
    }

    public void checkpoint(String relay, String stream, long cursor, boolean complete) throws Exception {
        db.write(c ->
            update(
                c,
                "INSERT INTO relay_checkpoints VALUES(?,?,?,?,?) ON CONFLICT DO UPDATE SET completed=COALESCE(excluded.completed,completed),cursor=excluded.cursor,state=excluded.state",
                relay,
                stream,
                complete ? cursor : null,
                cursor,
                complete ? "COMPLETE" : "INCOMPLETE"
            )
        );
    }
}
