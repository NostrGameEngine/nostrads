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
import static org.ngengine.nostrads.delegate.storage.sqlite.Database.*;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import org.ngengine.nostr4j.event.*;
import org.ngengine.nostr4j.keypair.*;
import org.ngengine.nostr4j.signer.*;
import org.ngengine.nostrads.delegate.*;
import org.ngengine.nostrads.protocol.*;
import org.ngengine.nostrads.protocol.negotiation.*;
import org.ngengine.nostrads.protocol.types.*;
import org.ngengine.platform.*;

public class TestProtocol {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private final NostrKeyPairSigner delegate = NostrKeyPairSigner.generate(), advertiser =
        NostrKeyPairSigner.generate(), viewer = NostrKeyPairSigner.generate();
    private final String secret = "7".repeat(64);
    private final Map<String, Object> config = Map.of(
        "confirmationUrl",
        "https://example.org/confirm",
        "maxCreatives",
        1,
        "minBidDifficulty",
        5
    );

    private AdBidEvent campaign(String name) throws Exception {
        return campaign(name, 5);
    }

    private AdBidEvent campaign(String name, int bits) throws Exception {
        AdSize size = AdSize.HORIZONTAL_480x60;
        String connection =
            "nostr+walletconnect://" +
            NostrPrivateKey.generate().getPublicKey().asHex() +
            "?relay=wss%3A%2F%2F192.0.2.1&secret=" +
            NostrPrivateKey.generate().asHex();
        return new AdBidEvent.BidBuilder(new AdTaxonomy(), name)
            .withDifficulty(bits)
            .withDescription("Test campaign")
            .withMIMEType(AdMimeType.TEXT_PLAIN)
            .withPayload("Visit")
            .withDimensions(size)
            .withAspectRatio(size.getAspectRatio())
            .withLink("https://advertiser.example/")
            .withCallToAction("Visit")
            .withBidMsats(21000)
            .withPriceSlot(AdPriceSlot.fromValue(21000))
            .withExpiration(Instant.now().plusSeconds(1200))
            .withClickConfirmation(true)
            .withDelegate(
                delegate.getPublicKey().await(),
                Map.of("nwc", connection, "dailyBudget", 50000, "confirmationSecret", secret)
            )
            .build(advertiser)
            .await();
    }

    private AdOfferEvent offer(AdBidEvent campaign) throws Exception {
        return offer(campaign, 0);
    }

    private AdOfferEvent offer(AdBidEvent campaign, int difficulty) throws Exception {
        AdOfferEvent.OfferBuilder builder = new AdOfferEvent.OfferBuilder(viewer.getPublicKey().await());
        if (difficulty != 0) builder.withContent("difficulty", difficulty);
        return builder.withExpiration(Instant.now().plusSeconds(120)).build(viewer, campaign).await();
    }

    @Test
    public void reservationsPrecedeSlowChecks() throws Exception {
        try (Database db = new Database(temp.getRoot().toPath().resolve("db"), delegate.getPublicKey().await().asHex())) {
            Bids bids = new Bids(db, Settings.from(config), Clock.systemUTC());
            AdBidEvent first = campaign("a"), second = campaign("b");
            assertEquals(
                Bids.Result.INACTIVE,
                bids.admit(
                    first,
                    true,
                    () -> {
                        assertNull(bids.event(first.getId(), true));
                        assertEquals(1, bids.active());
                        assertEquals(
                            Bids.Result.FULL,
                            bids.admit(
                                second,
                                true,
                                () -> {
                                    throw new AssertionError("Quota bypass");
                                }
                            )
                        );
                        return false;
                    }
                )
            );
            assertEquals(0, bids.active());
            assertEquals(Bids.Result.ACTIVE, bids.admit(first, true, () -> true));
        }
    }

    @Test
    public void delegateNeverMinesForTheViewer() throws Exception {
        try (Database db = new Database(temp.getRoot().toPath().resolve("db"), delegate.getPublicKey().await().asHex())) {
            Bids bids = new Bids(db, Settings.from(config), Clock.systemUTC());
            Outbox out = new Outbox(bids, List.of("relay"));
            Ledger ledger = new Ledger(bids, out);
            Negotiations server = new Negotiations(
                config,
                delegate,
                bids,
                ledger,
                out,
                id -> "payout",
                bid -> AsyncTask.completed(true)
            );
            AdBidEvent insufficient = campaign("missing", 0);
            server.revision(insufficient);
            assertFalse(bids.active(insufficient.getId()));
            AdBidEvent bid = campaign("work");
            assertEquals(Duration.ofDays(7), bid.getConversionWindow());
            server.revision(bid);
            AdOfferEvent challenge = offer(bid, 5);
            server.offer(challenge, false);
            server.offer(challenge, false);
            assertEquals(1, out.due().size());
            SignedNostrEvent signed = SignedNostrEvent.fromJSON(out.due().getFirst().event());
            assertTrue(signed.verify());
            assertNull(signed.getTag("nonce"));
            AdAcceptOfferEvent accepted = AdNegotiationEvent.<AdAcceptOfferEvent>cast(viewer, signed, challenge).await();
            assertEquals(challenge.getId(), accepted.getTargetEvent());
            assertEquals(0, accepted.getRequestedDifficultyToRespond());
            assertEquals(0, ledger.find(challenge.getId()).penalty());
        }
    }

    @Test
    public void onlyTheFlaggedViewerHasToWork() throws Exception {
        try (Database db = new Database(temp.getRoot().toPath().resolve("db"), delegate.getPublicKey().await().asHex())) {
            Bids bids = new Bids(db, Settings.from(config), Clock.systemUTC());
            Outbox out = new Outbox(bids, List.of("relay"));
            Ledger ledger = new Ledger(bids, out);
            Negotiations server = new Negotiations(
                config,
                delegate,
                bids,
                ledger,
                out,
                id -> "payout",
                event -> AsyncTask.completed(true)
            );
            AdBidEvent bid = campaign("challenge");
            server.revision(bid);
            String key = viewer.getPublicKey().await().asHex();
            db.write(c -> {
                for (int i = 0; i < 30; i++) {
                    Interactions.record(c, bid.getId(), "peer" + (i % 6), bids.now() - 600, true);
                    Interactions.record(c, bid.getId(), key, bids.now() - 600, false);
                }
                return null;
            });
            AdOfferEvent offered = offer(bid);
            server.offer(offered, false);
            SignedNostrEvent reply = SignedNostrEvent.fromJSON(out.due().getFirst().event());
            AdAcceptOfferEvent accepted = AdNegotiationEvent.<AdAcceptOfferEvent>cast(viewer, reply, offered).await();
            int bits = accepted.getRequestedDifficultyToRespond();
            assertTrue(bits > 0);
            assertNull(reply.getTag("nonce"));
            server.confirmClick(bid.getId(), offered.getId());
            AdPaymentRequestEvent.PaymentRequestBuilder request = new AdPaymentRequestEvent.PaymentRequestBuilder();
            request.withMessage("interaction").withExpiration(Instant.now().plusSeconds(60));
            server.signal(request.build(viewer, offered).await());
            assertTrue(ledger.work(false).isEmpty());
            AdPaymentRequestEvent.PaymentRequestBuilder retry = new AdPaymentRequestEvent.PaymentRequestBuilder();
            retry.withMessage("interaction").withExpiration(Instant.now().plusSeconds(60));
            AdPaymentRequestEvent worked = retry.build(viewer, offered, bits).await();
            assertTrue(AdBidEvent.hasWork(worked, bits));
            server.signal(worked);
            assertEquals(1, ledger.work(false).size());
        }
    }

    @Test
    public void signedClickAtCapacity() throws Exception {
        try (Database db = new Database(temp.getRoot().toPath().resolve("db"), delegate.getPublicKey().await().asHex())) {
            Bids bids = new Bids(db, Settings.from(config), Clock.systemUTC());
            Outbox out = new Outbox(bids, List.of("relay"));
            Ledger ledger = new Ledger(bids, out);
            Negotiations server = new Negotiations(
                config,
                delegate,
                bids,
                ledger,
                out,
                id -> "payout",
                bid -> AsyncTask.completed(true)
            );
            AdBidEvent bid = campaign("a"), blocked = campaign("b");
            server.revision(bid);
            server.revision(blocked);
            assertEquals(1, bids.active());
            AdOfferEvent ignored = offer(blocked);
            server.offer(ignored, false);
            assertNull(ledger.find(ignored.getId()));
            AdOfferEvent good = offer(bid);
            server.offer(good, false);
            server.offer(good, false);
            assertEquals(bid.getId(), server.confirmationRevision(bid.getPubkey().asHex(), bid.getAdId(), good.getId()));
            assertThrows(
                IllegalArgumentException.class,
                () -> server.confirmationRevision(bid.getPubkey().asHex(), "other", good.getId())
            );
            assertEquals(secret, server.getClickConfirmationSecret(bid.getId(), good.getId()).await());
            SignedNostrEvent acceptance = SignedNostrEvent.fromJSON(
                out.due().stream().filter(d -> d.kind().equals("accept")).findFirst().orElseThrow().event()
            );
            assertNull(acceptance.getTag("nonce"));
            assertTrue(AdNegotiationEvent.cast(viewer, acceptance, good).await() instanceof AdAcceptOfferEvent);
            server.confirmClick(bid.getId(), good.getId());
            assertTrue(ledger.work(false).isEmpty());
            AdPaymentRequestEvent request = new AdPaymentRequestEvent.PaymentRequestBuilder()
                .withMessage("Click")
                .withExpiration(Instant.now().plusSeconds(90))
                .build(viewer, good)
                .await();
            server.signal(request);
            server.signal(request);
            assertEquals(1, ledger.work(false).size());
            Ledger.Leg leg = ledger.work(false).getFirst();
            assertTrue(ledger.begin(leg, "hash", "request"));
            ledger.finish(leg, Ledger.Outcome.SUCCEEDED, 500L, server.outcome(leg, true));
            assertEquals(1, out.due().stream().filter(d -> d.kind().equals("payout")).count());
            assertTrue(ledger.work(false).isEmpty());
        }
    }

    @Test
    public void staleRelayCannotReopenAdmission() throws Exception {
        try (Database db = new Database(temp.getRoot().toPath().resolve("db"), delegate.getPublicKey().await().asHex())) {
            long[] time = { 10000 };
            Bids bids = new Bids(
                db,
                Settings.from(config),
                new Clock() {
                    public ZoneId getZone() {
                        return ZoneOffset.UTC;
                    }

                    public Clock withZone(ZoneId zone) {
                        return this;
                    }

                    public Instant instant() {
                        return Instant.ofEpochSecond(time[0]);
                    }
                }
            );
            Outbox out = new Outbox(bids, List.of("online", "offline"));
            DelegateAnnouncementService discovery = new DelegateAnnouncementService(out, delegate, config);
            discovery.start(null);
            Outbox.Delivery old = out.due().getFirst();
            assertTrue(out.current(old));
            db.write(c -> bids.record(c, "bid", "author", "a", null, time[0], time[0] + 1, "raw", false));
            discovery.tick();
            assertFalse(out.current(old));
            out.delivered(old, true);
            SignedNostrEvent withdrawal = SignedNostrEvent.fromJSON(out.due().getFirst().event());
            assertEquals(5, withdrawal.getKind());
            assertTrue(withdrawal.verify());
            assertEquals("0", withdrawal.getFirstTagFirstValue("k"));
            assertEquals(old.id(), withdrawal.getFirstTagFirstValue("e"));
            discovery.start(null);
            assertEquals(2, out.due().size());
            time[0]++;
            bids.expire();
            discovery.tick();
            Outbox.Delivery latest = out.due().stream().filter(d -> d.kind().equals("profile")).findFirst().orElseThrow();
            assertNotEquals(old.id(), latest.id());
            assertTrue(out.current(latest));
            assertFalse(withdrawal.toEventJSON().contains(latest.id()));
        }
    }

    @Test
    public void offlineMigrationAndRollback() throws Exception {
        Path path = temp.getRoot().toPath().resolve("db");
        Settings settings = Settings.from(Map.of("databasePath", path.toString()));
        AdBidEvent campaign = campaign("old");
        Map<String, byte[]> files = new HashMap<>();
        files.put("nostrads/accepted-bids", NGEPlatform.get().toJSON(Map.of(campaign.getId(), campaign.toMap())).getBytes());
        files.put(
            "nostrads/tracker",
            NGEPlatform
                .get()
                .toJSON(
                    Map.of(
                        campaign.getId(),
                        Map.of(
                            "budget",
                            Map.of(
                                "value",
                                42,
                                "maxValue",
                                500,
                                "lastReset",
                                222222,
                                "resetIntervalSeconds",
                                86400,
                                "previousWindows",
                                Map.of("135822", 199)
                            )
                        )
                    )
                )
                .getBytes()
        );
        LegacyMigration migration = new LegacyMigration(files);
        migration.migrate(settings, delegate, config, true);
        assertFalse(Files.exists(path));
        assertThrows(Exception.class, () -> migration.migrate(settings, viewer, config, false));
        assertFalse(Files.exists(path));
        migration.migrate(settings, delegate, config, false);
        migration.migrate(settings, delegate, config, false);
        Path backup = path.resolveSibling("backup");
        Files.copy(path, backup);
        try (Database db = new Database(backup, delegate.getPublicKey().await().asHex())) {
            db.verify();
            assertEquals(241L, (long) db.read(c -> number(c, "SELECT sum(spent) FROM budget_windows")));
            assertEquals(1L, (long) db.read(c -> number(c, "SELECT active FROM instance")));
        }
    }
}
