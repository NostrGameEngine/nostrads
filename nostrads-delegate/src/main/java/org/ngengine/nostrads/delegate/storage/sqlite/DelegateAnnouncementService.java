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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import org.ngengine.nostr4j.event.*;
import org.ngengine.nostr4j.nip01.Nip01UserMetadata;
import org.ngengine.nostr4j.signer.NostrSigner;
import org.ngengine.nostrads.delegate.Settings;
import org.ngengine.nostrads.protocol.AdProfileMetadata;

/** Generation-fenced publication. Deletions use exact historical IDs and stay useful even after reopening. */
public final class DelegateAnnouncementService {

    private final NostrSigner signer;
    private final Outbox out;
    private final Database db;
    private final Map<String, Object> config;

    private record State(long generation, boolean visible, long time, String template) {}

    public DelegateAnnouncementService(Outbox out, NostrSigner signer, Map<String, Object> config) {
        this.signer = signer;
        this.out = out;
        db = out.bids.db;
        this.config = config;
    }

    private UnsignedNostrEvent profile(String template, boolean visible) {
        SignedNostrEvent previous = template == null ? null : SignedNostrEvent.fromJSON(template);
        Nip01UserMetadata user = previous == null ? new Nip01UserMetadata() : new Nip01UserMetadata(previous);
        String name = (String) config.getOrDefault("displayName", config.getOrDefault("name", "Nostr Ads Delegate"));
        if (visible) {
            user.setName(name);
            user.setDisplayName(name);
            user.setAbout(
                (String) config.getOrDefault(
                    "about",
                    "Manages NIP-AD campaign placements and Lightning payouts for advertisers."
                )
            );
            user.setWebsite((String) config.getOrDefault("website", "https://nostr-ads.ngengine.org"));
            if (config.containsKey("picture")) user.setPicture((String) config.get("picture"));
            user.metadata.put(
                AdProfileMetadata.FEES,
                config.get("feeCollectorLnAddress") == null
                    ? AdProfileMetadata.fees(0, 0, 0)
                    : AdProfileMetadata.fees(
                        Settings.amount(config.getOrDefault("minFeeMsats", 0)),
                        Double.parseDouble(config.getOrDefault("percentFee", 0.01).toString()),
                        Settings.amount(config.getOrDefault("maxFeeMsats", 10000))
                    )
            );
            user.metadata.put(AdProfileMetadata.BID_DIFFICULTY, out.bids.settings.minBidDifficulty());
            user.metadata.remove("nostrads:click_confirmation");
            user.metadata.remove(AdProfileMetadata.INTERACTION_CONFIRMATION);
            if (config.containsKey("confirmationUrl")) user.metadata.put(
                AdProfileMetadata.INTERACTION_CONFIRMATION,
                Map.of("url", config.get("confirmationUrl"))
            );
        }
        UnsignedNostrEvent event = new UnsignedNostrEvent().withKind(0).withContent(user.toUpdateEvent().getContent());
        boolean other = false;
        if (previous != null) for (List<String> row : previous.getTagRows()) {
            if (row.isEmpty()) continue;
            if (row.size() > 1 && row.getFirst().equals("t")) {
                if (row.get(1).equals(AdProfileMetadata.DELEGATE)) continue;
                other = true;
            }
            event.withTag(row.getFirst(), row.subList(1, row.size()));
        }
        if (visible) event.withTag("t", AdProfileMetadata.DELEGATE);
        return other || visible ? event : null;
    }

    /** Import only signed profiles belonging to this identity. A failed fetch never clears local history. */
    public void start(SignedNostrEvent previous) throws Exception {
        if (
            previous != null &&
            (previous.getKind() != 0 || !previous.verify() || !previous.getPubkey().equals(signer.getPublicKey().await()))
        ) throw new IllegalArgumentException("Invalid delegate profile");
        String hash = HexFormat
            .of()
            .formatHex(
                MessageDigest
                    .getInstance("SHA-256")
                    .digest((profile(null, true).getContent() + out.relays).getBytes(StandardCharsets.UTF_8))
            );
        db.write(c -> {
            if (previous != null) {
                long time = previous.getCreatedAt().getEpochSecond();
                update(
                    c,
                    "UPDATE instance SET profile_time=?,template=?,announced=-1 WHERE profile_time<?",
                    time,
                    previous.toEventJSON(),
                    time
                );
                if (AdProfileMetadata.hasRole(previous, AdProfileMetadata.DELEGATE)) for (String relay : out.relays) update(
                    c,
                    "INSERT OR IGNORE INTO announcements(event_id,relay,generation) VALUES(?,?,0)",
                    previous.getId(),
                    relay
                );
            }
            if (
                update(c, "UPDATE instance SET generation=generation+1,config_hash=? WHERE config_hash IS NOT ?", hash, hash) >
                0
            ) update(c, "UPDATE outbox SET state='OBSOLETE' WHERE generation IS NOT NULL AND state='PENDING'");
            return null;
        });
        tick();
    }

    public void tick() throws Exception {
        State state = db.read(c ->
            rows(
                c,
                "SELECT generation,visible,profile_time,template FROM instance WHERE announced<>generation",
                r -> new State(r.getLong(1), r.getBoolean(2), r.getLong(3), r.getString(4))
            )
                .stream()
                .findFirst()
                .orElse(null)
        );
        if (state == null) return;
        long now = out.bids.now();
        if (!state.visible) {
            List<String> ids = db.read(c ->
                rows(c, "SELECT DISTINCT event_id FROM announcements WHERE withdrawn_by IS NULL LIMIT 90", r -> r.getString(1))
            );
            if (!ids.isEmpty()) {
                UnsignedNostrEvent deletion = new UnsignedNostrEvent()
                    .withKind(5)
                    .withContent("")
                    .withTag("k", "0")
                    .createdAt(Instant.ofEpochSecond(now));
                for (String id : ids) deletion.withTag("e", id);
                SignedNostrEvent signed = signer.sign(deletion).await();
                db.write(c -> {
                    if (number(c, "SELECT generation FROM instance") != state.generation) return null;
                    Set<String> destinations = new LinkedHashSet<>(out.relays);
                    for (String id : ids) {
                        destinations.addAll(
                            rows(c, "SELECT relay FROM announcements WHERE event_id=?", r -> r.getString(1), id)
                        );
                        update(
                            c,
                            "UPDATE announcements SET withdrawn_by=? WHERE event_id=? AND withdrawn_by IS NULL",
                            signed.getId(),
                            id
                        );
                    }
                    out.append(
                        c,
                        signed.getId(),
                        "withdraw",
                        "profile",
                        signed.toEventJSON(),
                        null,
                        null,
                        List.copyOf(destinations)
                    );
                    return null;
                });
                if (ids.size() == 90) return;
            }
        }
        UnsignedNostrEvent next = profile(state.template, state.visible);
        if (next != null && now <= state.time) return;
        SignedNostrEvent event = next == null ? null : signer.sign(next.createdAt(Instant.ofEpochSecond(now))).await();
        db.write(c -> {
            if (
                update(
                    c,
                    "UPDATE instance SET announced=generation WHERE generation=? AND announced<>generation",
                    state.generation
                ) ==
                0
            ) return null;
            if (event != null) {
                update(c, "UPDATE instance SET profile_time=?,template=?", now, event.toEventJSON());
                if (state.visible) for (String relay : out.relays) update(
                    c,
                    "INSERT INTO announcements(event_id,relay,generation) VALUES(?,?,?)",
                    event.getId(),
                    relay,
                    state.generation
                );
                out.append(c, event.getId(), "profile", "profile", event.toEventJSON(), null, state.generation, out.relays);
            }
            return null;
        });
    }
}
