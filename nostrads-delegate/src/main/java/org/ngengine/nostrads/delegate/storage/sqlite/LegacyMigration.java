/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.delegate.storage.sqlite;

import static org.ngengine.nostrads.delegate.Settings.amount;
import static org.ngengine.nostrads.delegate.storage.sqlite.Database.*;

import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import org.ngengine.nostr4j.event.*;
import org.ngengine.nostr4j.signer.NostrSigner;
import org.ngengine.nostrads.delegate.*;
import org.ngengine.nostrads.protocol.*;
import org.ngengine.nostrads.protocol.negotiation.*;
import org.ngengine.platform.*;

/** Read-only VStore importer. Never open a relay, create a wallet or replace an existing ledger. */
public final class LegacyMigration {

    private final Map<String, byte[]> files = new TreeMap<>();
    private static final String TRACKER = "nostrads/tracker", BIDS = "nostrads/accepted-bids", CANCEL =
        "nostrads/cancellation-tombstones", CLICKS = "nostrads/click-confirmations";

    public LegacyMigration(String name) throws Exception {
        for (String file : List.of(TRACKER, BIDS, CANCEL, CLICKS)) {
            VStore store = NGEPlatform
                .get()
                .getDataStore(name, file.equals(TRACKER) ? "tracker" : file.equals(CLICKS) ? "clicks" : "cancellations");
            if (store.exists(file).await()) files.put(file, store.readFully(file).await());
        }
        VStore penalties = NGEPlatform.get().getDataStore(name, "penalty");
        List<String> paths;
        try {
            paths = penalties.listAll().await();
        } catch (NoSuchFileException absent) {
            paths = List.of();
        }
        for (String path : paths) if (path.startsWith("nostrads/powlist/") && path.endsWith(".dat")) files.put(
            path,
            penalties.readFully(path).await()
        );
    }

    LegacyMigration(Map<String, byte[]> snapshot) {
        files.putAll(snapshot);
    }

    public boolean present() {
        return !files.isEmpty();
    }

    private String fingerprint() throws Exception {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        for (Map.Entry<String, byte[]> entry : files.entrySet()) {
            byte[] name = entry.getKey().getBytes(StandardCharsets.UTF_8);
            hash.update(ByteBuffer.allocate(Integer.BYTES).putInt(name.length).array());
            hash.update(name);
            hash.update(MessageDigest.getInstance("SHA-256").digest(entry.getValue()));
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> read(String path) {
        if (!files.containsKey(path)) return Map.of();
        return Objects.requireNonNull(
            NGEPlatform.get().fromJSON(new String(files.get(path), StandardCharsets.UTF_8), Map.class)
        );
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object v) {
        return (Map<String, Object>) Objects.requireNonNull(v);
    }

    private static String id(String value) {
        if (!value.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Invalid legacy ID");
        return value;
    }

    private void counters(Connection c) throws Exception {
        for (Map.Entry<String, Object> item : read(TRACKER).entrySet()) {
            for (Map.Entry<String, Object> counter : object(item.getValue()).entrySet()) {
                Map<String, Object> data = object(counter.getValue());
                String name = counter.getKey();
                if (!Set.of("budget", "payouts").contains(name)) throw new IllegalArgumentException("Invalid counter");
                long start = amount(data.get("lastReset")), duration = amount(data.get("resetIntervalSeconds")), max = amount(
                    data.get("maxValue")
                );
                update(
                    c,
                    "INSERT INTO budget_windows VALUES(?,?,?,?,?,0,?)",
                    id(item.getKey()),
                    name,
                    start,
                    duration,
                    max,
                    amount(data.get("value"))
                );
                for (Map.Entry<String, Object> older : object(data.getOrDefault("previousWindows", Map.of())).entrySet()) {
                    long old = Long.parseLong(older.getKey());
                    if (old < 0 || old >= start) throw new IllegalArgumentException("Inconsistent tracker window");
                    update(
                        c,
                        "INSERT INTO budget_windows VALUES(?,?,?,?,?,0,?)",
                        item.getKey(),
                        name,
                        old,
                        duration,
                        max,
                        amount(older.getValue())
                    );
                }
            }
        }
        for (Map.Entry<String, byte[]> entry : files.entrySet()) if (entry.getKey().startsWith("nostrads/powlist/")) {
            if (entry.getValue().length != 4) throw new IllegalArgumentException("Invalid penalty");
            String path = entry.getKey();
            String key = path.substring(path.lastIndexOf('/') + 1, path.length() - 4);
            org.ngengine.nostr4j.keypair.NostrPublicKey.fromBech32(key);
            update(
                c,
                "INSERT INTO penalties VALUES(?,?,NULL)",
                key,
                ByteBuffer.wrap(entry.getValue()).order(ByteOrder.LITTLE_ENDIAN).getInt()
            );
        }
    }

    private void restore(Bids bids, String owner) throws Exception {
        Map<String, Object> cancellations = read(CANCEL);
        bids.db.write(c -> {
            counters(c);
            for (String type : List.of("ids", "coordinates")) for (Map.Entry<String, Object> entry : object(
                cancellations.getOrDefault(type, Map.of())
            )
                .entrySet()) {
                String[] parts = entry.getKey().split(":", 2);
                String author = id(parts[0]);
                if (
                    type.equals("coordinates") && !parts[1].startsWith("30100:" + author + ":")
                ) throw new IllegalArgumentException("Invalid legacy coordinate");
                bids.cancel(c, author, type.equals("ids") ? "e" : "a", parts[1], amount(entry.getValue()), "legacy");
            }
            return null;
        });
        for (Map.Entry<String, Object> item : read(BIDS).entrySet()) {
            SignedNostrEvent e = new SignedNostrEvent(object(item.getValue()));
            if (
                !e.verify() ||
                e.getKind() != 30100 ||
                !item.getKey().equals(e.getId()) ||
                !owner.equals(e.getFirstTagFirstValue("D"))
            ) throw new IllegalArgumentException("Mismatched legacy bid");
            bids.db.write(c ->
                bids.record(
                    c,
                    e.getId(),
                    e.getPubkey().asHex(),
                    e.getFirstTagFirstValue("d"),
                    e.getFirstTagFirstValue("campaign"),
                    e.getCreatedAt().getEpochSecond(),
                    e.getExpiration().getEpochSecond(),
                    e.toEventJSON(),
                    true
                )
            );
        }
    }

    private void clicks(Bids bids, NostrSigner signer, Map<String, Object> config) throws Exception {
        Outbox out = new Outbox(bids, List.of("offline"));
        Ledger ledger = new Ledger(bids, out);
        Negotiations protocol = new Negotiations(
            config,
            signer,
            bids,
            ledger,
            out,
            ignored -> null,
            bid -> AsyncTask.completed(true)
        );
        for (Map.Entry<String, Object> item : read(CLICKS).entrySet()) {
            Map<String, Object> data = object(item.getValue());
            String key = id(item.getKey()), bidId = id((String) data.get("bid"));
            String state = (String) data.get("status");
            SignedNostrEvent offer = new SignedNostrEvent(object(data.get("offer")));
            if (
                !key.equals(offer.getId()) ||
                !offer.verify() ||
                !bidId.equals(offer.getFirstTagFirstValue("d")) ||
                !signer.getPublicKey().await().asHex().equals(offer.getFirstTagFirstValue("p"))
            ) throw new IllegalArgumentException("Mismatched legacy offer");
            SignedNostrEvent request = data.containsKey("request") ? new SignedNostrEvent(object(data.get("request"))) : null;
            if (
                request != null &&
                (
                    !request.verify() ||
                    !request.getPubkey().equals(offer.getPubkey()) ||
                    !key.equals(request.getFirstTagFirstValue("d"))
                )
            ) throw new IllegalArgumentException("Mismatched legacy request");
            long expires = amount(data.get("expires"));
            AdBidEvent bid = protocol.bid(bidId, true);
            if (
                "waiting".equals(state) &&
                bid != null &&
                expires > bids.now() &&
                data.get("payout") instanceof String dest && !dest.isBlank()
            ) {
                AdOfferEvent parsed = AdNegotiationEvent.<AdOfferEvent>cast(signer, offer, null).await();
                if (
                    !"https".equalsIgnoreCase(new org.ngengine.lnurl.LnUrl(dest).toURI().getScheme())
                ) throw new IllegalArgumentException("Invalid legacy payout");
                if (
                    (bid.getTargetedApps() != null && !bid.getTargetedApps().contains(parsed.getAppPubkey())) ||
                    (bid.getTargetedOfferers() != null && !bid.getTargetedOfferers().contains(parsed.getPubkey()))
                ) throw new IllegalArgumentException("Legacy targeting mismatch");
                if (
                    !ledger.insertOffer(
                        new Ledger.Offer(
                            key,
                            bidId,
                            offer.getPubkey().asHex(),
                            parsed.getAppPubkey().asHex(),
                            expires,
                            offer.toEventJSON(),
                            dest,
                            bid.requiresClickConfirmation(),
                            0
                        ),
                        null,
                        protocol.terms(bid)
                    )
                ) throw new IllegalArgumentException("Cannot restore offer");
                if (request != null) {
                    AdPaymentRequestEvent payment = AdNegotiationEvent
                        .<AdPaymentRequestEvent>cast(signer, request, parsed)
                        .await();
                    if (!payment.getCounterparty().equals(signer.getPublicKey().await())) throw new IllegalArgumentException(
                        "Wrong payment delegate"
                    );
                }
                bids.db.write(c ->
                    update(
                        c,
                        "UPDATE offers SET request=?,payment_requested_at=?,confirmed_at=? WHERE offer_id=?",
                        request == null ? null : request.toEventJSON(),
                        request == null ? null : request.getCreatedAt().getEpochSecond(),
                        Boolean.TRUE.equals(data.get("confirmed")) ? bids.now() : null,
                        key
                    )
                );
            } else {
                String status =
                    switch (state) {
                        case "processing" -> "UNKNOWN";
                        case "paid", "closed" -> state.toUpperCase(Locale.ROOT);
                        default -> "REVIEW";
                    };
                bids.db.write(c ->
                    update(c, "INSERT INTO legacy_reviews VALUES(?,?,?,?)", key, bidId, status, NGEPlatform.get().toJSON(data))
                );
            }
        }
    }

    public void migrate(Settings settings, NostrSigner signer, Map<String, Object> config, boolean dry) throws Exception {
        if (!present()) throw new IllegalStateException("No VStore state found for this name");
        Path path = settings.database().toAbsolutePath();
        String owner = signer.getPublicKey().await().asHex(), fingerprint = fingerprint();
        if (Files.exists(path)) {
            try (Database existing = new Database(path, owner)) {
                existing.verify();
                if (
                    !fingerprint.equals(existing.read(c -> string(c, "SELECT fingerprint FROM instance")))
                ) throw new IllegalStateException("Different ledger already exists");
                System.out.println("Migration already completed");
                return;
            }
        }
        Path tmp = path.resolveSibling("migration-" + UUID.randomUUID() + ".sqlite");
        try (Database db = new Database(tmp, owner)) {
            Bids bids = new Bids(db, settings, Clock.systemUTC());
            restore(bids, owner);
            clicks(bids, signer, config);
            db.write(c -> update(c, "UPDATE instance SET fingerprint=?", fingerprint));
            db.verify();
            System.out.println(
                db.<String>read(c ->
                    "Migration owner=" +
                    owner +
                    " dryRun=" +
                    dry +
                    " active=" +
                    number(c, "SELECT active FROM instance") +
                    " waiting=" +
                    number(c, "SELECT waiting FROM instance") +
                    " review=" +
                    number(c, "SELECT count(*) FROM legacy_reviews") +
                    " windows=" +
                    number(c, "SELECT count(*) FROM budget_windows") +
                    " committedMsats=" +
                    number(c, "SELECT sum(spent) FROM budget_windows WHERE counter='budget'")
                )
            );
            if (!dry) db.activate(path);
        } finally {
            for (String suffix : List.of("", "-shm", "-wal")) Files.deleteIfExists(Path.of(tmp + suffix));
        }
    }
}
