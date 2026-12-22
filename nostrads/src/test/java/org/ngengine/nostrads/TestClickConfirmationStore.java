/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 *
 * 1. Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 *
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 *
 * 3. Neither the name of the copyright holder nor the names of its
 *    contributors may be used to endorse or promote products derived from
 *    this software without specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
 * FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
 * DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
 * SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
 * CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
 * OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
 * OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */

package org.ngengine.nostrads;

import static org.junit.Assert.*;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.Test;
import org.ngengine.nostr4j.event.UnsignedNostrEvent;
import org.ngengine.nostr4j.signer.NostrKeyPairSigner;
import org.ngengine.nostrads.client.services.delegate.ClickConfirmationStore;
import org.ngengine.nostrads.protocol.negotiation.AdOfferEvent;
import org.ngengine.nostrads.protocol.negotiation.AdPaymentRequestEvent;
import org.ngengine.platform.AsyncTask;
import org.ngengine.platform.NGEPlatform;
import org.ngengine.platform.VStore;

public class TestClickConfirmationStore {

    private static final String BID = "a".repeat(64);
    private final NostrKeyPairSigner signer = NostrKeyPairSigner.generate();

    private AdOfferEvent offer() throws Exception {
        return new AdOfferEvent(
            signer,
            signer
                .sign(
                    new UnsignedNostrEvent()
                        .withKind(30101)
                        .withTag("d", BID)
                        .withContent("encrypted offer " + System.nanoTime())
                )
                .await(),
            Map.of("type", "offer")
        );
    }

    private AdPaymentRequestEvent request(AdOfferEvent offer) throws Exception {
        return new AdPaymentRequestEvent(
            signer,
            signer
                .sign(
                    new UnsignedNostrEvent()
                        .withKind(30101)
                        .withTag("d", offer.getId())
                        .withContent("encrypted payment request")
                )
                .await(),
            offer,
            Map.of("type", "payment_request", "message", "Clicked")
        );
    }

    @Test(timeout = 10000)
    public void recordsOfferAfterPenaltyLookupOnTheSameStorageQueue() throws Exception {
        NGEPlatform platform = NGEPlatform.get();
        VStore disk = platform.getDataStore("unit-tests-clicks-" + System.nanoTime(), "clicks");
        try (ClickConfirmationStore store = new ClickConfirmationStore(disk)) {
            AdOfferEvent offer = offer();
            CountDownLatch started = new CountDownLatch(1);
            AtomicReference<Consumer<Integer>> finishLookup = new AtomicReference<>();
            AsyncTask<Integer> lookup = platform
                .getVStoreQueue()
                .enqueue((resolve, reject) -> {
                    finishLookup.set(resolve);
                    started.countDown();
                });
            assertTrue(started.await(2, TimeUnit.SECONDS));
            AsyncTask<Boolean> acceptance = lookup.compose(penalty ->
                store.accept(BID, offer, Instant.now().plusSeconds(60), true)
            );
            // Resolve only after registering the continuation, just like an asynchronous disk read.
            Thread.ofVirtual().start(() -> finishLookup.get().accept(0));
            assertTrue(acceptance.await());
            try (ClickConfirmationStore reopened = new ClickConfirmationStore(disk)) {
                reopened.requireActive(BID, offer.getId());
            }
        }
    }

    @Test(timeout = 10000)
    public void failedOfferWriteDoesNotReserveTheOffer() throws Exception {
        MemoryStore disk = new MemoryStore();
        try (ClickConfirmationStore store = new ClickConfirmationStore(disk)) {
            AdOfferEvent offer = offer();
            Instant deadline = Instant.now().plusSeconds(60);
            disk.fail.set(true);
            assertThrows(Exception.class, () -> store.accept(BID, offer, deadline, true).await());
            assertTrue(store.recoverable().isEmpty());
            disk.fail.set(false);
            assertTrue(store.accept(BID, offer, deadline, true).await());
        }
    }

    @Test(timeout = 10000)
    public void waitsForConfirmationAndClaimsOnlyOnce() throws Exception {
        ClickConfirmationStore store = new ClickConfirmationStore(null);
        AdOfferEvent offer = offer();
        assertTrue(store.accept(BID, offer, Instant.now().plusSeconds(60), true).await());
        CountDownLatch authorized = new CountDownLatch(1);
        AtomicInteger claims = new AtomicInteger();
        AsyncTask<Void> payment = store.awaitPayment(BID, offer.getId(), request(offer));
        payment.then(ignored -> {
            claims.incrementAndGet();
            authorized.countDown();
            return null;
        });
        assertFalse("Payment started without destination confirmation", authorized.await(50, TimeUnit.MILLISECONDS));
        store.confirm(BID, offer.getId());
        assertTrue(authorized.await(2, TimeUnit.SECONDS));
        for (int i = 0; i < 10; i++) store.confirm(BID, offer.getId());
        assertEquals(1, claims.get());
        assertTrue(store.recoverable().isEmpty());
        assertFalse(store.accept(BID, offer, Instant.now().plusSeconds(60), true).await());
        AdPaymentRequestEvent duplicate = request(offer);
        assertThrows(Exception.class, () -> store.awaitPayment(BID, offer.getId(), duplicate).await());
    }

    @Test(timeout = 10000)
    public void acceptsConfirmationBeforePaymentRequest() throws Exception {
        ClickConfirmationStore store = new ClickConfirmationStore(null);
        AdOfferEvent offer = offer();
        store.accept(BID, offer, Instant.now().plusSeconds(60), true).await();
        store.confirm(BID, offer.getId());
        assertEquals(1, store.recoverable().size());
        store.awaitPayment(BID, offer.getId(), request(offer)).await();
        assertTrue(store.recoverable().isEmpty());
    }

    @Test(timeout = 10000)
    public void restoresWaitingRequestsButNeverReplaysClaimedPayments() throws Exception {
        MemoryStore disk = new MemoryStore();
        ClickConfirmationStore first = new ClickConfirmationStore(disk);
        AdOfferEvent offer = offer();
        Instant deadline = Instant.now().plusSeconds(60);
        first.accept(BID, offer, deadline, true).await();
        first.awaitPayment(BID, offer.getId(), request(offer));
        ClickConfirmationStore restored = new ClickConfirmationStore(disk);
        Map<String, Object> saved = restored.recoverable().get(0);
        assertTrue(saved.containsKey("request"));
        assertEquals(deadline.getEpochSecond(), ((Number) saved.get("expires")).longValue());
        AsyncTask<Void> payment = restored.awaitPayment(BID, offer.getId(), request(offer));
        restored.confirm(BID, offer.getId());
        payment.await();
        assertTrue(new ClickConfirmationStore(disk).recoverable().isEmpty());
    }

    @Test(timeout = 10000)
    public void expiredWrongCampaignAndCancelledOffersCannotBeConfirmed() throws Exception {
        ClickConfirmationStore store = new ClickConfirmationStore(null);
        AdOfferEvent offer = offer();
        store.accept(BID, offer, Instant.now().minusSeconds(1), true).await();
        assertThrows(IllegalArgumentException.class, () -> store.confirm(BID, offer.getId()));
        AdOfferEvent other = offer();
        store.accept(BID, other, Instant.now().plusSeconds(60), true).await();
        assertThrows(IllegalArgumentException.class, () -> store.confirm("b".repeat(64), other.getId()));
        store.finish(other.getId(), "closed");
        assertThrows(IllegalArgumentException.class, () -> store.confirm(BID, other.getId()));
    }

    @Test(timeout = 10000)
    public void persistenceFailureDoesNotAuthorizePaymentAndCanBeRetried() throws Exception {
        MemoryStore disk = new MemoryStore();
        ClickConfirmationStore store = new ClickConfirmationStore(disk);
        AdOfferEvent offer = offer();
        store.accept(BID, offer, Instant.now().plusSeconds(60), true).await();
        CountDownLatch authorized = new CountDownLatch(1);
        AsyncTask<Void> payment = store.awaitPayment(BID, offer.getId(), request(offer));
        payment.then(ignored -> {
            authorized.countDown();
            return null;
        });
        disk.fail.set(true);
        assertThrows(IllegalStateException.class, () -> store.confirm(BID, offer.getId()));
        assertFalse(authorized.await(50, TimeUnit.MILLISECONDS));
        disk.fail.set(false);
        store.confirm(BID, offer.getId());
        assertTrue(authorized.await(2, TimeUnit.SECONDS));
    }

    @Test(timeout = 10000)
    public void unverifiedCampaignStillRequiresPaymentRequest() throws Exception {
        ClickConfirmationStore store = new ClickConfirmationStore(null);
        AdOfferEvent offer = offer();
        store.accept(BID, offer, Instant.now().plusSeconds(60), false).await();
        assertEquals(1, store.recoverable().size());
        store.awaitPayment(BID, offer.getId(), request(offer)).await();
        assertTrue(store.recoverable().isEmpty());
    }

    @Test(timeout = 10000)
    public void recordingConfirmationDoesNotWaitForThePayoutCallback() throws Exception {
        try (ClickConfirmationStore store = new ClickConfirmationStore(null)) {
            AdOfferEvent offer = offer();
            store.accept(BID, offer, Instant.now().plusSeconds(60), true).await();
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch confirmed = new CountDownLatch(1);
            store
                .awaitPayment(BID, offer.getId(), request(offer))
                .then(ignored -> {
                    started.countDown();
                    release.await(5, TimeUnit.SECONDS);
                    return null;
                });
            Thread confirmer = Thread
                .ofVirtual()
                .start(() -> {
                    store.confirm(BID, offer.getId());
                    confirmed.countDown();
                });
            try {
                assertTrue(started.await(2, TimeUnit.SECONDS));
                assertTrue("The API confirmation waited for payment processing", confirmed.await(2, TimeUnit.SECONDS));
            } finally {
                release.countDown();
                confirmer.join(2000);
            }
        }
    }

    @Test(timeout = 10000)
    public void failedPaymentClaimCanBeRetriedWithoutLosingItsCallback() throws Exception {
        MemoryStore disk = new MemoryStore();
        try (ClickConfirmationStore store = new ClickConfirmationStore(disk)) {
            AdOfferEvent offer = offer();
            store.accept(BID, offer, Instant.now().plusSeconds(60), true).await();
            AsyncTask<Void> payment = store.awaitPayment(BID, offer.getId(), request(offer));
            disk.failAt.set(disk.writes.get() + 2);
            assertThrows(IllegalStateException.class, () -> store.confirm(BID, offer.getId()));
            assertFalse(payment.isDone());
            disk.failAt.set(0);
            store.confirm(BID, offer.getId());
            payment.await();
            assertTrue(store.recoverable().isEmpty());
        }
    }

    @Test(timeout = 10000)
    public void failedConfirmationBeforeRequestCannotAuthorizePayment() throws Exception {
        MemoryStore disk = new MemoryStore();
        AdOfferEvent offer = offer();
        try (ClickConfirmationStore store = new ClickConfirmationStore(disk)) {
            store.accept(BID, offer, Instant.now().plusSeconds(60), true).await();
            disk.fail.set(true);
            assertThrows(IllegalStateException.class, () -> store.confirm(BID, offer.getId()));
            disk.fail.set(false);
            CountDownLatch authorized = new CountDownLatch(1);
            store
                .awaitPayment(BID, offer.getId(), request(offer))
                .then(ignored -> {
                    authorized.countDown();
                    return null;
                });
            assertFalse("A failed confirmation was retained in memory", authorized.await(150, TimeUnit.MILLISECONDS));
            try (ClickConfirmationStore restored = new ClickConfirmationStore(disk)) {
                assertFalse(Boolean.TRUE.equals(restored.recoverable().get(0).get("confirmed")));
            }
            store.confirm(BID, offer.getId());
            assertTrue(authorized.await(2, TimeUnit.SECONDS));
        }
    }

    @Test(timeout = 10000)
    public void simultaneousConfirmationsClaimPaymentOnlyOnce() throws Exception {
        MemoryStore disk = new MemoryStore();
        AdOfferEvent offer = offer();
        try (ClickConfirmationStore store = new ClickConfirmationStore(disk)) {
            store.accept(BID, offer, Instant.now().plusSeconds(60), true).await();
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(24);
            CountDownLatch authorized = new CountDownLatch(1);
            AtomicInteger claims = new AtomicInteger();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            store
                .awaitPayment(BID, offer.getId(), request(offer))
                .then(ignored -> {
                    claims.incrementAndGet();
                    authorized.countDown();
                    return null;
                });
            for (int i = 0; i < 24; i++) {
                Thread.startVirtualThread(() -> {
                    try {
                        start.await();
                        store.confirm(BID, offer.getId());
                    } catch (Throwable error) {
                        failure.compareAndSet(null, error);
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertTrue(done.await(5, TimeUnit.SECONDS));
            assertNull(failure.get());
            assertTrue(authorized.await(2, TimeUnit.SECONDS));
            assertEquals(1, claims.get());
            try (ClickConfirmationStore restored = new ClickConfirmationStore(disk)) {
                assertTrue(restored.recoverable().isEmpty());
            }
        }
    }

    private static class MemoryStore extends VStore {

        private final AtomicReference<byte[]> bytes = new AtomicReference<>();
        private final AtomicBoolean fail = new AtomicBoolean();
        private final AtomicInteger writes = new AtomicInteger();
        private final AtomicInteger failAt = new AtomicInteger();

        MemoryStore() {
            super(null);
        }

        @Override
        public AsyncTask<Boolean> exists(String path) {
            return AsyncTask.completed(bytes.get() != null);
        }

        @Override
        public AsyncTask<byte[]> readFully(String path) {
            return AsyncTask.completed(bytes.get().clone());
        }

        @Override
        public AsyncTask<Void> writeFully(String path, byte[] value) {
            if (fail.get() || writes.incrementAndGet() == failAt.get()) return AsyncTask.failed(
                new IllegalStateException("Disk unavailable")
            );
            bytes.set(value.clone());
            return AsyncTask.completed(null);
        }
    }
}
