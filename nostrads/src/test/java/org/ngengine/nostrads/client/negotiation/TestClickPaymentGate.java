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

package org.ngengine.nostrads.client.negotiation;

import static org.junit.Assert.*;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.ngengine.bolt11.Bolt11NetworkType;
import org.ngengine.lnurl.LnAddress;
import org.ngengine.nostr4j.NostrPool;
import org.ngengine.nostr4j.event.UnsignedNostrEvent;
import org.ngengine.nostr4j.signer.NostrKeyPairSigner;
import org.ngengine.nostrads.client.services.AbstractAdService;
import org.ngengine.nostrads.client.services.delegate.ClickConfirmationStore;
import org.ngengine.nostrads.protocol.AdBidEvent;
import org.ngengine.nostrads.protocol.negotiation.AdBailEvent;
import org.ngengine.nostrads.protocol.negotiation.AdOfferEvent;
import org.ngengine.nostrads.protocol.negotiation.AdPaymentRequestEvent;
import org.ngengine.nostrads.protocol.types.AdTaxonomy;
import org.ngengine.platform.AsyncTask;
import org.ngengine.platform.NGEPlatform;

public class TestClickPaymentGate {

    @Test(timeout = 10000)
    public void invoiceAcquisitionWaitsForConfirmationAndStartsOnlyOnce() throws Exception {
        try (Fixture fixture = new Fixture(); ClickConfirmationStore store = new ClickConfirmationStore(null)) {
            assertTrue(store.accept(fixture.bid.getId(), fixture.offer, Instant.now().plusSeconds(60), true).await());
            fixture.handler.setPaymentGate(request -> store.awaitPayment(fixture.bid.getId(), fixture.offer.getId(), request));
            fixture.handler.receive(fixture.request);
            assertFalse(fixture.handler.started.await(50, TimeUnit.MILLISECONDS));
            store.confirm(fixture.bid.getId(), fixture.offer.getId());
            assertTrue(fixture.handler.started.await(2, TimeUnit.SECONDS));
            fixture.handler.receive(fixture.request);
            store.confirm(fixture.bid.getId(), fixture.offer.getId());
            assertEquals(1, fixture.handler.invoices.get());
        }
    }

    @Test(timeout = 10000)
    public void closingWhileWaitingCannotStartAnInvoiceLater() throws Exception {
        try (Fixture fixture = new Fixture(); ClickConfirmationStore store = new ClickConfirmationStore(null)) {
            assertTrue(store.accept(fixture.bid.getId(), fixture.offer, Instant.now().plusSeconds(60), true).await());
            fixture.handler.setPaymentGate(request -> store.awaitPayment(fixture.bid.getId(), fixture.offer.getId(), request));
            fixture.handler.receive(fixture.request);
            fixture.handler.close();
            store.confirm(fixture.bid.getId(), fixture.offer.getId());
            assertFalse(fixture.handler.started.await(100, TimeUnit.MILLISECONDS));
        }
    }

    @Test(timeout = 10000)
    public void missingConfirmationServiceFailsClosed() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.handler.receive(fixture.request);
            assertFalse(fixture.handler.started.await(100, TimeUnit.MILLISECONDS));
        }
    }

    @Test(timeout = 10000)
    public void closeNotifiesOnceOutsideNegotiationAndServiceLocks() throws Exception {
        try (Fixture fixture = new Fixture()) {
            class Service extends AbstractAdService {

                Service() throws Exception {
                    super(fixture.pool, fixture.viewer, null);
                    startService();
                    registerNegotiation(fixture.handler, fixture.viewer.getPublicKey().await());
                }

                void discard() {
                    unregisterNegotiation(fixture.handler);
                }
            }
            try (Service service = new Service()) {
                AtomicInteger calls = new AtomicInteger();
                fixture.handler.addListener(
                    new NegotiationHandler.Listener() {
                        @Override
                        public void onBail(
                            NegotiationHandler negotiation,
                            AdBailEvent event,
                            boolean initiatedByCounterparty
                        ) {}

                        @Override
                        public void onClose(NegotiationHandler negotiation, AdOfferEvent offer) {
                            assertTrue(negotiation.isClosed());
                            assertFalse(Thread.holdsLock(negotiation));
                            assertFalse(Thread.holdsLock(service));
                            assertSame(fixture.offer, offer);
                            calls.incrementAndGet();
                            negotiation.close();
                        }
                    }
                );
                service.discard();
                fixture.handler.close();
                assertEquals(1, calls.get());
            }
        }
    }

    @Test(timeout = 10000)
    public void publisherShutdownPreservesARequestedPayment() throws Exception {
        try (Fixture fixture = new Fixture()) {
            for (boolean clicked : new boolean[] { false, true }) {
                AtomicInteger cancellations = new AtomicInteger();
                class Viewer extends OffererNegotiationHandler {

                    Viewer() throws Exception {
                        super(fixture.viewer.getPublicKey().await(), fixture.pool, fixture.viewer, fixture.bid, 0);
                        open(fixture.offer);
                    }

                    void click() {
                        requestPayment("Clicked");
                    }

                    @Override
                    public AsyncTask<Void> bail(AdBailEvent.Reason reason) {
                        cancellations.incrementAndGet();
                        return AsyncTask.completed(null);
                    }
                }
                Viewer viewer = new Viewer();
                class Publisher extends AbstractAdService {

                    Publisher() throws Exception {
                        super(fixture.pool, fixture.viewer, null);
                        startService();
                        registerNegotiation(viewer, fixture.delegate.getPublicKey().await());
                    }
                }
                try (Publisher publisher = new Publisher()) {
                    if (clicked) viewer.click();
                }
                assertTrue(viewer.isClosed());
                assertEquals(clicked ? 0 : 1, cancellations.get());
            }
        }
    }

    private static class Handler extends DelegateNegotiationHandler {

        final AtomicInteger invoices = new AtomicInteger();
        final CountDownLatch started = new CountDownLatch(1);

        Handler(NostrPool pool, NostrKeyPairSigner signer, AdBidEvent bid) throws Exception {
            super(new LnAddress("app@example.com"), pool, signer, bid, 0, Bolt11NetworkType.MAINNET);
        }

        @Override
        protected void initiatePayout(AdPaymentRequestEvent request) {
            invoices.incrementAndGet();
            started.countDown();
        }

        void receive(AdPaymentRequestEvent request) {
            super.onEvent(request);
        }
    }

    private static class Fixture implements AutoCloseable {

        final NostrPool pool = new NostrPool();
        final NostrKeyPairSigner delegate = NostrKeyPairSigner.generate();
        final NostrKeyPairSigner viewer = NostrKeyPairSigner.generate();
        final AdBidEvent bid;
        final AdOfferEvent offer;
        final AdPaymentRequestEvent request;
        final Handler handler;

        Fixture() throws Exception {
            bid =
                new AdBidEvent(
                    new AdTaxonomy(),
                    delegate
                        .sign(
                            new UnsignedNostrEvent()
                                .withKind(30100)
                                .withTag("d", "test")
                                .withTag("k", "interaction")
                                .withTag("D", delegate.getPublicKey().await().asHex())
                                .withContent(
                                    NGEPlatform.get().toJSON(Map.of("hold_time", 60, "interaction_confirmation", true))
                                )
                        )
                        .await()
                );
            AdOfferEvent.OfferBuilder builder = new AdOfferEvent.OfferBuilder(viewer.getPublicKey().await());
            builder.withExpiration(Instant.now().plusSeconds(60));
            offer = builder.build(viewer, bid).await();
            AdPaymentRequestEvent.PaymentRequestBuilder payment = new AdPaymentRequestEvent.PaymentRequestBuilder();
            payment.withMessage("Clicked");
            payment.withExpiration(Instant.now().plusSeconds(60));
            request = payment.build(viewer, offer, 0).await();
            handler = new Handler(pool, delegate, bid);
            handler.open(offer);
        }

        @Override
        public void close() {
            handler.close();
            pool.close();
        }
    }
}
