/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.Test;
import org.ngengine.nostr4j.NostrPool;
import org.ngengine.nostr4j.event.SignedNostrEvent;
import org.ngengine.nostr4j.event.UnsignedNostrEvent;
import org.ngengine.nostr4j.keypair.NostrPrivateKey;
import org.ngengine.nostr4j.signer.NostrKeyPairSigner;
import org.ngengine.nostrads.client.services.AbstractAdService;
import org.ngengine.nostrads.client.services.PenaltyStorage;
import org.ngengine.nostrads.client.services.delegate.DelegateService;
import org.ngengine.nostrads.client.services.delegate.Tracker;
import org.ngengine.nostrads.protocol.AdBidEvent;
import org.ngengine.nostrads.protocol.negotiation.AdOfferEvent;
import org.ngengine.nostrads.protocol.types.AdMimeType;
import org.ngengine.nostrads.protocol.types.AdPriceSlot;
import org.ngengine.nostrads.protocol.types.AdSize;
import org.ngengine.nostrads.protocol.types.AdTaxonomy;
import org.ngengine.platform.AsyncTask;
import org.ngengine.platform.NGEPlatform;
import org.ngengine.platform.VStore;

public class TestDelegateCapacity {

    @Test
    public void defaultCapacityExceedsLegacyLimitsAndSupportsExplicitQuota() throws Exception {
        VStore store = new VStore(null) {
            @Override
            public AsyncTask<Boolean> exists(String path) {
                return AsyncTask.completed(false);
            }

            @Override
            public AsyncTask<Void> writeFully(String path, byte[] data) {
                return AsyncTask.completed(null);
            }
        };
        AdTaxonomy taxonomy = new AdTaxonomy();
        NostrKeyPairSigner signer = NostrKeyPairSigner.generate();
        AdBidEvent candidate = new AdBidEvent(
            taxonomy,
            signer.sign(new UnsignedNostrEvent().withKind(30100).withTag("d", "capacity-test").withContent("{}")).await()
        );
        NostrPool pool = new NostrPool();
        try (
            Tracker tracker = new Tracker(store);
            DelegateService service = new DelegateService(
                pool,
                signer,
                taxonomy,
                null,
                null,
                new PenaltyStorage(store),
                tracker
            )
        ) {
            Method reserve = DelegateService.class.getDeclaredMethod("reserveBid", AdBidEvent.class);
            reserve.setAccessible(true);
            Method capacity = DelegateService.class.getDeclaredMethod("hasTrackingCapacity", AdBidEvent.class);
            capacity.setAccessible(true);
            for (int i = 0; i < 8; i++) reserve.invoke(service, campaign(signer, signer, i));
            assertTrue((Boolean) capacity.invoke(service, candidate));
            service.setMaxTrackedBidsPerAdvertiser(32);
            assertTrue((Boolean) capacity.invoke(service, candidate));
            for (int i = 8; i < 32; i++) reserve.invoke(service, campaign(signer, signer, i));
            assertFalse((Boolean) capacity.invoke(service, candidate));
            service.setMaxTrackedBidsPerAdvertiser(64);
            assertTrue((Boolean) capacity.invoke(service, candidate));
            NostrKeyPairSigner other = NostrKeyPairSigner.generate();
            for (int i = 32; i < 64; i++) reserve.invoke(service, campaign(signer, other, i));
            assertTrue((Boolean) capacity.invoke(service, candidate));
            service.setMaxTrackedBidsPerAdvertiser(0);
            for (int i = 64; i < 74; i++) reserve.invoke(service, campaign(signer, signer, i));
            assertTrue((Boolean) capacity.invoke(service, candidate));
            service.setMaxTrackedBidsPerAdvertiser(1000);
            assertThrows(IllegalArgumentException.class, () -> service.setMaxTrackedBidsPerAdvertiser(-1));
        } finally {
            pool.close();
        }
    }

    private static AdBidEvent campaign(NostrKeyPairSigner delegate, NostrKeyPairSigner advertiser, int index) throws Exception {
        AdSize size = AdSize.HORIZONTAL_480x60;
        String connection =
            "nostr+walletconnect://" +
            NostrPrivateKey.generate().getPublicKey().asHex() +
            "?relay=wss%3A%2F%2F192.0.2.1&secret=" +
            NostrPrivateKey.generate().asHex();
        return new AdBidEvent.BidBuilder(new AdTaxonomy(), "campaign-" + index)
            .withDifficulty(4)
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
            .withDelegate(delegate.getPublicKey().await(), Map.of("nwc", connection, "dailyBudget", 50000))
            .build(advertiser)
            .await();
    }

    @Test(timeout = 20000)
    public void campaignsWaitForStorageWithoutBlockingOtherBids() throws Exception {
        int count = 18;
        CountDownLatch submitted = new CountDownLatch(count);
        AtomicReference<Consumer<Void>> release = new AtomicReference<>();
        AsyncTask<Void> disk = NGEPlatform.get().wrapPromise((resolve, reject) -> release.set(resolve));
        VStore store = new VStore(null) {
            @Override
            public AsyncTask<Boolean> exists(String path) {
                return AsyncTask.completed(false);
            }

            @Override
            public AsyncTask<Void> writeFully(String path, byte[] data) {
                if (!path.equals("nostrads/accepted-bids")) return AsyncTask.completed(null);
                submitted.countDown();
                return disk;
            }
        };
        NostrKeyPairSigner signer = NostrKeyPairSigner.generate();
        NostrKeyPairSigner advertiser = NostrKeyPairSigner.generate();
        NostrPool pool = new NostrPool();
        try (
            Tracker tracker = new Tracker(store);
            DelegateService service = new DelegateService(pool, signer, null, null, null, new PenaltyStorage(store), tracker)
        ) {
            service.setMinBidDifficulty(4);
            service.setCancellationStore(store);
            service.setMaxTrackedBidsPerAdvertiser(count);
            Method process = DelegateService.class.getDeclaredMethod("processBid", SignedNostrEvent.class);
            process.setAccessible(true);
            Field listeners = DelegateService.class.getDeclaredField("negotiationListeners");
            listeners.setAccessible(true);
            Map<?, ?> active = (Map<?, ?>) listeners.get(service);
            List<AsyncTask<?>> tasks = new ArrayList<>();
            AdBidEvent cancelled = campaign(signer, advertiser, 0);
            AdBidEvent delayed = campaign(signer, advertiser, 1);
            Field seenField = DelegateService.class.getDeclaredField("seenOffersByBid");
            seenField.setAccessible(true);
            Map<?, ?> seen = (Map<?, ?>) seenField.get(service);
            AdOfferEvent early = new AdOfferEvent.OfferBuilder(advertiser.getPublicKey().await())
                .withExpiration(Instant.now().plusSeconds(120))
                .build(advertiser, delayed)
                .await();
            try {
                tasks.add((AsyncTask<?>) process.invoke(service, cancelled));
                tasks.add((AsyncTask<?>) process.invoke(service, delayed));
                for (int i = 2; i < count; i++) {
                    tasks.add((AsyncTask<?>) process.invoke(service, campaign(signer, advertiser, i)));
                }
                assertTrue(submitted.await(5, TimeUnit.SECONDS));
                assertTrue(active.isEmpty());
                assertTrue(tasks.stream().noneMatch(AsyncTask::isDone));

                Method receive = DelegateService.class.getDeclaredMethod("onNegotiation", SignedNostrEvent.class);
                receive.setAccessible(true);
                receive.invoke(service, early);
                receive.invoke(service, early);
                receive.invoke(
                    service,
                    new AdOfferEvent.OfferBuilder(advertiser.getPublicKey().await())
                        .withExpiration(Instant.now().plusSeconds(120))
                        .build(advertiser, cancelled)
                        .await()
                );
                assertTrue(seen.isEmpty());

                SignedNostrEvent deletion = advertiser
                    .sign(new UnsignedNostrEvent().withKind(5).withTag("e", cancelled.getId()).withContent(""))
                    .await();
                Method cancel = AbstractAdService.class.getDeclaredMethod("processCancellationEvent", SignedNostrEvent.class);
                cancel.setAccessible(true);
                cancel.invoke(service, deletion);
            } finally {
                release.get().accept(null);
            }
            assertThrows(Exception.class, () -> tasks.get(0).await());
            for (int i = 1; i < count; i++) tasks.get(i).await();
            assertFalse(active.containsKey(cancelled.getId()));
            assertEquals(count - 1, active.size());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                Object offers = seen.get(delayed.getId());
                if (offers != null) {
                    synchronized (offers) {
                        if (Set.of(early.getId()).equals(offers)) {
                            assertEquals(1, seen.size());
                            return;
                        }
                    }
                }
                Thread.sleep(10);
            }
            throw new AssertionError("The early offer was not processed after the campaign was saved");
        } finally {
            pool.close();
        }
    }

    @Test(timeout = 10000)
    public void storageFailureStopsCampaignAcceptance() throws Exception {
        VStore store = new VStore(null) {
            @Override
            public AsyncTask<Boolean> exists(String path) {
                return AsyncTask.completed(false);
            }

            @Override
            public AsyncTask<Void> writeFully(String path, byte[] data) {
                if (path.equals("nostrads/accepted-bids")) return AsyncTask.failed(
                    new IllegalStateException("Disk unavailable")
                );
                return AsyncTask.completed(null);
            }
        };
        NostrKeyPairSigner signer = NostrKeyPairSigner.generate();
        NostrPool pool = new NostrPool();
        try (
            Tracker tracker = new Tracker(store);
            DelegateService service = new DelegateService(pool, signer, null, null, null, new PenaltyStorage(store), tracker)
        ) {
            service.setMinBidDifficulty(4);
            service.setCancellationStore(store);
            Method process = DelegateService.class.getDeclaredMethod("processBid", SignedNostrEvent.class);
            process.setAccessible(true);
            AdBidEvent bid = campaign(signer, NostrKeyPairSigner.generate(), 0);
            AsyncTask<?> task = (AsyncTask<?>) process.invoke(service, bid);
            assertThrows(Exception.class, task::await);
            assertThrows(IllegalStateException.class, () -> service.handleBid(bid));
        } finally {
            pool.close();
        }
    }
}
