/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.client.services.display;

import static org.junit.Assert.*;

import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import org.ngengine.nostr4j.NostrFilter;
import org.ngengine.nostr4j.NostrPool;
import org.ngengine.nostr4j.event.SignedNostrEvent;
import org.ngengine.nostr4j.pool.fetchpolicy.NostrPoolFetchPolicy;
import org.ngengine.nostr4j.signer.NostrKeyPairSigner;
import org.ngengine.nostrads.client.services.PenaltyStorage;
import org.ngengine.nostrads.protocol.AdBidEvent;
import org.ngengine.nostrads.protocol.BidPerformance;
import org.ngengine.nostrads.protocol.types.*;
import org.ngengine.platform.AsyncTask;
import org.ngengine.platform.VStore;

public class TestPerformanceLabels {

    private final NostrKeyPairSigner advertiser = NostrKeyPairSigner.generate();
    private final NostrKeyPairSigner delegate = NostrKeyPairSigner.generate();
    private final NostrKeyPairSigner other = NostrKeyPairSigner.generate();
    private final long now = Instant.now().getEpochSecond();
    private final AtomicLong clock = new AtomicLong(now);
    private final PenaltyStorage history = new PenaltyStorage(null, clock::get);

    private AdBidEvent bid(String d, NostrKeyPairSigner author, NostrKeyPairSigner service, long price) throws Exception {
        return new AdBidEvent.BidBuilder(new AdTaxonomy(null), d)
            .withDescription("Placement")
            .withMIMEType(AdMimeType.TEXT_PLAIN)
            .withPayload("Visit")
            .withDimensions(AdSize.RECTANGLE_256x256)
            .withAspectRatio(AdAspectRatio.RATIO_1_1)
            .withLink("https://example.org")
            .withPriceSlot(AdPriceSlot.BTC1_000)
            .withBidMsats(price)
            .withDelegate(service.getPublicKey().await(), null)
            .withExpiration(Instant.now().plusSeconds(600))
            .build(author)
            .await();
    }

    private SignedNostrEvent label(String target, int conversions, long time) throws Exception {
        return delegate
            .sign(BidPerformance.label(target, conversions == 0 ? 5000 : 1000, conversions, conversions, 0, time))
            .await();
    }

    private void observe(SignedNostrEvent event) {
        BidPerformance report = BidPerformance.parse(event, clock.get());
        assertNotNull(report);
        history.observe(event.getPubkey().asHex(), report);
    }

    @Test
    public void editKeepsAddressAndNewCreativeInheritsOnlyTheAuthor() throws Exception {
        AdBidEvent first = bid("first", advertiser, delegate, 1000);
        AdBidEvent edited = bid("first", advertiser, delegate, 1200);
        AdBidEvent second = bid("second", advertiser, delegate, 1000);
        AdBidEvent moved = bid("first", advertiser, other, 1000);
        AdBidEvent unrelated = bid("first", other, delegate, 1000);
        observe(label(first.getCoordinates().coords(), 0, now));
        observe(label(first.getCoordinates().coords(), 1000, now - 1));
        assertEquals(0, history.weight(edited), 0);
        assertEquals(1, history.weight(second), 0);
        observe(label(advertiser.getPublicKey().await().asHex(), 0, now));
        assertEquals(0, history.weight(second), 0);
        assertEquals(1, history.weight(moved), 0);
        assertEquals(1, history.weight(unrelated), 0);
        observe(label(second.getCoordinates().coords(), 900, now));
        assertTrue(history.weight(second) > 1);
        clock.addAndGet(1200);
        assertEquals(1, history.weight(first), 0);
    }

    @Test
    public void localSilenceOutweighsInflatedClaimsAndRecovers() throws Exception {
        AdBidEvent ad = bid("test", advertiser, delegate, 1000);
        AdBidEvent sibling = bid("other", other, delegate, 1000);
        AdBidEvent moved = bid("test", advertiser, other, 1000);
        observe(label(ad.getCoordinates().coords(), 1000, now));
        observe(label(ad.getPubkey().asHex(), 1000, now));
        assertTrue(history.weight(ad) > 1 && history.weight(ad) < 1.8);
        history.failed(ad, false);
        assertTrue(history.weight(ad) < 0.5);
        assertEquals(0.84 / 3, history.weight(sibling), 1e-8);
        assertEquals(1, history.weight(moved), 0);
        history.failed(ad, false);
        history.failed(ad, false);
        assertEquals(0, history.weight(ad), 0);
        clock.addAndGet(1800);
        assertTrue(history.weight(ad) > 0.6 && history.weight(ad) < 1);
        clock.addAndGet(48 * 3600);
        assertEquals(1, history.weight(ad), 0);
        history.interacted(ad);
        assertEquals(1 / 2.35, history.weight(ad), 1e-8);
        clock.addAndGet(300);
        assertEquals(1, history.weight(ad), 0);
    }

    @Test
    public void rewardsPayoutSizeAndIgnoresMalformedOrExpiredReports() throws Exception {
        AdBidEvent rare = bid("rare", advertiser, delegate, 100000);
        String target = rare.getCoordinates().coords();
        assertNull(BidPerformance.parse(label(target, 500, now - 1200), now));
        assertNull(BidPerformance.parse(label(target, 500, now + 1), now));
        assertNull(
            BidPerformance.parse(
                delegate
                    .sign(
                        BidPerformance.label(target, 20, 10, 9, 1, now).withTag("p", advertiser.getPublicKey().await().asHex())
                    )
                    .await(),
                now
            )
        );
        assertThrows(IllegalArgumentException.class, () -> BidPerformance.label(target, 19, 10, 9, 1, now));
        observe(delegate.sign(BidPerformance.label(target, 1000, 0, 0, 0, now - 1)).await());
        assertTrue(history.weight(rare) > 0);
        observe(label(target, 10, now));
        assertTrue(history.weight(rare) > 1);
        assertTrue(history.weight(bid("rare", advertiser, delegate, 1000)) < 1);
    }

    @Test
    public void oneBatchedLookupRanksBeforeAnyOffer() throws Exception {
        AdBidEvent bad = bid("bad", advertiser, delegate, 1000);
        AdBidEvent good = bid("good", other, delegate, 1000);
        SignedNostrEvent low = label(bad.getPubkey().asHex(), 0, now);
        SignedNostrEvent impostor = other
            .sign(BidPerformance.label(good.getCoordinates().coords(), 5000, 0, 0, 0, now))
            .await();
        Adspace space = new Adspace(
            good.getPubkey(),
            good.getPubkey(),
            AdAspectRatio.RATIO_1_1,
            AdPriceSlot.BTC1_000,
            List.of(AdMimeType.TEXT_PLAIN)
        );
        class Pool extends NostrPool {

            int lookups;

            @Override
            public AsyncTask<List<SignedNostrEvent>> fetch(Collection<NostrFilter> filters, NostrPoolFetchPolicy policy) {
                if (!filters.iterator().next().getKinds().contains(1985)) return AsyncTask.completed(List.of(bad, good));
                lookups++;
                assertEquals(2, filters.size());
                for (NostrFilter f : filters) {
                    assertEquals(List.of(delegateKey()), f.getAuthors());
                    assertEquals(List.of(BidPerformance.NAMESPACE), f.getTagValues("L"));
                    assertTrue(f.getTagValues("p") != null || f.getTagValues("a") != null);
                }
                return AsyncTask.completed(List.of(low, impostor));
            }

            String delegateKey() {
                return good.getDelegate().asHex();
            }
        }
        Pool pool = new Pool();
        try {
            RankedAdsQueue queue = new RankedAdsQueue(new AdTaxonomy(null), pool, history, new HashMap<>(), space);
            assertEquals(good.getId(), queue.get(256, 256, null).get().getId());
            assertNull(queue.get(256, 256, ad -> ad.getId().equals(bad.getId())));
            assertEquals(1, pool.lookups);
        } finally {
            pool.close();
            pool.clean();
        }
    }

    @Test
    public void marketUsesOneMedianPerDelegateAndExpires() throws Exception {
        NostrKeyPairSigner third = NostrKeyPairSigner.generate();
        List<AdBidEvent> bids = new java.util.ArrayList<>();
        for (NostrKeyPairSigner signer : List.of(delegate, other, third)) {
            int count = signer == third ? 1000 : 200;
            for (int i = 0; i < (signer == third ? 15 : 1); i++) {
                AdBidEvent ad = bid("ad" + bids.size(), advertiser, signer, 1000);
                observe(signer.sign(BidPerformance.label(ad.getCoordinates().coords(), 1000, count, count, 0, now)).await());
                bids.add(ad);
            }
        }
        assertEquals(0.1, history.reference(bids.subList(0, 2), 1000), 0);
        double value = BidPerformance.parse(label("example", 200, now), now).score() / 10000.0;
        assertEquals((0.1 + value) / 2, history.reference(bids, 1000), 1e-9);
        clock.addAndGet(1200);
        assertEquals(0.1, history.reference(bids, 1000), 0);
    }

    @Test
    public void onlyPreviouslySeenForecastsCountOnceWithoutAppFeedback() throws Exception {
        AdBidEvent first = bid("first", advertiser, delegate, 1000);
        AdBidEvent sibling = bid("second", other, delegate, 1000);
        AdBidEvent moved = bid("first", advertiser, other, 1000);
        String key = first.getPubkey().asHex();
        observe(label(key, 1000, now));
        clock.addAndGet(600);
        SignedNostrEvent contradicted = delegate
            .sign(BidPerformance.label(key, 1000, 1000, 1000, 0, now + 600, 100, 0))
            .await();
        observe(contradicted);
        double loss = history.weight(sibling);
        assertTrue(loss < 0.95 && loss > 0.9);
        observe(contradicted);
        assertEquals(loss, history.weight(sibling), 0);
        assertEquals(1, history.weight(moved), 0);
        PenaltyStorage cold = new PenaltyStorage(null, clock::get);
        cold.observe(delegate.getPublicKey().await().asHex(), BidPerformance.parse(label(key, 1000, now), clock.get()));
        cold.observe(delegate.getPublicKey().await().asHex(), BidPerformance.parse(contradicted, clock.get()));
        assertEquals(1, cold.weight(sibling), 0);
        clock.addAndGet(600);
        observe(delegate.sign(BidPerformance.label(key, 1000, 1000, 1000, 0, now + 1200)).await());
        assertTrue(history.weight(sibling) > loss);
        assertNull(
            BidPerformance.parse(
                delegate.sign(BidPerformance.label(key, 50, 5, 5, 0, clock.get()).withTag("outcome", "10001", "50")).await(),
                clock.get()
            )
        );
        assertTrue(
            BidPerformance
                .parse(delegate.sign(BidPerformance.label(key, 100000, 1, 1, 0, clock.get())).await(), clock.get())
                .score() >
            0
        );
    }

    private static class Store extends VStore {

        byte[] state;

        Store() {
            super(null);
        }

        @Override
        public AsyncTask<Boolean> exists(String path) {
            return AsyncTask.completed(state != null);
        }

        @Override
        public AsyncTask<byte[]> readFully(String path) {
            return AsyncTask.completed(state);
        }

        @Override
        public AsyncTask<Void> writeFully(String path, byte[] data) {
            state = data;
            return AsyncTask.completed(null);
        }
    }

    private PenaltyStorage shared(Store store) {
        return new PenaltyStorage(store, clock::get, () -> AsyncTask.completed(() -> {}));
    }

    @Test
    public void independentReadersKeepBothTimeoutsAndRefreshBeforeSelection() throws Exception {
        Store store = new Store();
        PenaltyStorage left = shared(store);
        PenaltyStorage right = shared(store);
        AdBidEvent ad = bid("shared", advertiser, delegate, 1000);
        AdBidEvent alternative = bid("shared", advertiser, other, 1000);
        left.ready().await();
        right.ready().await();
        left.failed(ad, false);
        left.ready().await();
        double first = left.weight(ad);
        right.failed(ad, false);
        right.ready().await();
        left.ready().await();
        assertTrue(left.weight(ad) < first);
        assertEquals(left.weight(ad), right.weight(ad), 0);
        left.failed(ad, false);
        left.ready().await();
        right.ready().await();
        assertEquals(0, right.weight(ad), 0);
        assertEquals(1, right.weight(alternative), 0);
        clock.addAndGet(300);
        assertTrue(right.weight(ad) > 0);
    }

    @Test
    public void comparesAcrossSessionsWithoutReusingCachedReportsForSelection() throws Exception {
        Store store = new Store();
        AdBidEvent ad = bid("one", advertiser, delegate, 1000);
        AdBidEvent sibling = bid("two", other, delegate, 1000);
        String issuer = ad.getDelegate().asHex();
        String key = ad.getPubkey().asHex();
        PenaltyStorage first = shared(store);
        first.ready().await();
        first.observe(issuer, BidPerformance.parse(label(key, 1000, now), now));
        first.ready().await();
        assertTrue(first.weight(ad) > 1);
        clock.addAndGet(600);
        PenaltyStorage second = shared(store);
        second.ready().await();
        assertEquals(1, second.weight(ad), 0);
        BidPerformance result = BidPerformance.parse(
            delegate.sign(BidPerformance.label(key, 1000, 1000, 1000, 0, clock.get(), 100, 0)).await(),
            clock.get()
        );
        second.observe(issuer, result);
        second.ready().await();
        double weight = second.weight(sibling);
        assertTrue(weight > 0.9 && weight < 0.95);
        first.observe(issuer, result);
        first.ready().await();
        assertEquals(weight, first.weight(sibling), 1e-8);
        clock.addAndGet(48 * 3600);
        first.ready().await();
        assertEquals(1, first.weight(sibling), 0);
    }

    @Test
    public void unavailableStorageReleasesTheLockAndKeepsThisSessionUsable() throws Exception {
        Store denied = new Store() {
            @Override
            public AsyncTask<Void> writeFully(String path, byte[] data) {
                return AsyncTask.failed(new IllegalStateException("No storage access"));
            }
        };
        AtomicLong releases = new AtomicLong();
        PenaltyStorage local = new PenaltyStorage(denied, clock::get, () -> AsyncTask.completed(releases::incrementAndGet));
        AdBidEvent ad = bid("denied", advertiser, delegate, 1000);
        local.ready().await();
        local.failed(ad, false);
        local.ready().await();
        assertEquals(1, releases.get());
        assertTrue(local.weight(ad) < 1);
        local.accepted(ad);
        local.ready().await();
        assertTrue(local.weight(ad) < 1);
    }

    @Test
    public void reliabilitySurvivesRestartWithoutStoringInteractions() throws Exception {
        Store store = new Store();
        AdBidEvent ad = bid("saved", advertiser, delegate, 1000);
        PenaltyStorage before = new PenaltyStorage(store, clock::get);
        before.ready().await();
        before.failed(ad, false);
        before.ready().await();
        clock.addAndGet(900);
        PenaltyStorage after = new PenaltyStorage(store, clock::get);
        after.ready().await();
        assertTrue(before.weight(ad) < 1);
        assertEquals(before.weight(ad), after.weight(ad), 1e-8);
        after.accepted(ad);
        assertTrue(after.weight(ad) > before.weight(ad));
    }

    @Test
    public void rotationRespectsSelectionAndNeverForcesAnIneligibleAlternative() throws Exception {
        AdBidEvent leader = bid("leader", advertiser, delegate, 2000);
        AdBidEvent alternative = bid("second", advertiser, other, 1000);
        observe(label(leader.getCoordinates().coords(), 900, now));
        observe(other.sign(BidPerformance.label(alternative.getCoordinates().coords(), 1000, 400, 400, 0, now)).await());
        Adspace space = new Adspace(
            leader.getPubkey(),
            leader.getPubkey(),
            AdAspectRatio.RATIO_1_1,
            AdPriceSlot.BTC1_000,
            List.of(AdMimeType.TEXT_PLAIN)
        );
        NostrPool pool = new NostrPool() {
            @Override
            public AsyncTask<List<SignedNostrEvent>> fetch(Collection<NostrFilter> filters, NostrPoolFetchPolicy policy) {
                return AsyncTask.completed(
                    filters.iterator().next().getKinds().contains(1985) ? List.of() : List.of(leader, alternative)
                );
            }
        };
        try {
            RankedAdsQueue queue = new RankedAdsQueue(new AdTaxonomy(null), pool, history, new HashMap<>(), space);
            for (int i = 0; i < 4; i++) {
                assertEquals(leader.getId(), queue.get(256, 256, null).get().getId());
                queue.selected(leader);
            }
            assertEquals(
                leader.getId(),
                queue.get(256, 256, ad -> ad.getDelegate().equals(leader.getDelegate())).get().getId()
            );
            assertEquals(leader.getId(), queue.get(256, 256, null, false).get().getId());
            assertEquals(alternative.getId(), queue.get(256, 256, null).get().getId());
            history.rememberWork(alternative, 8);
            assertEquals(leader.getId(), queue.get(256, 256, null).get().getId());
        } finally {
            pool.close();
            pool.clean();
        }
    }
}
