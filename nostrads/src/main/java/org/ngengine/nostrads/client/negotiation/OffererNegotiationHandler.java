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

import jakarta.annotation.Nonnull;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.logging.Logger;
import org.ngengine.nostr4j.NostrPool;
import org.ngengine.nostr4j.keypair.NostrPublicKey;
import org.ngengine.nostr4j.proto.NostrMessageAck;
import org.ngengine.nostr4j.signer.NostrSigner;
import org.ngengine.nostrads.protocol.AdBidEvent;
import org.ngengine.nostrads.protocol.negotiation.AdAcceptOfferEvent;
import org.ngengine.nostrads.protocol.negotiation.AdBailEvent;
import org.ngengine.nostrads.protocol.negotiation.AdNegotiationEvent;
import org.ngengine.nostrads.protocol.negotiation.AdOfferEvent;
import org.ngengine.nostrads.protocol.negotiation.AdPaymentRequestEvent;
import org.ngengine.nostrads.protocol.negotiation.AdPayoutEvent;
import org.ngengine.platform.AsyncTask;
import org.ngengine.platform.NGEPlatform;

/**
 * Handle negotiation from the side of an offerer in the Ad network.
 */
public class OffererNegotiationHandler extends NegotiationHandler {

    private static final Logger logger = Logger.getLogger(OffererNegotiationHandler.class.getName());
    private final AtomicBoolean paymentRequested = new AtomicBoolean();

    public boolean hasRequestedPayment() {
        return paymentRequested.get();
    }

    private int paymentDifficulty;
    private final NostrPublicKey appKey;

    public static interface OfferListener extends NegotiationHandler.Listener {
        void verifyPayout(NegotiationHandler neg, AdPayoutEvent event);
        void onRequestingPayment(NegotiationHandler neg);

        default void onPaymentPublished(NegotiationHandler neg) {}

        default void onDifficulty(NegotiationHandler neg, int difficulty) {}

        void showAd(NegotiationHandler neg, AdAcceptOfferEvent acp, Consumer<String> notifyShown);
    }

    public OffererNegotiationHandler(
        @Nonnull NostrPublicKey appKey,
        @Nonnull NostrPool pool,
        @Nonnull NostrSigner signer,
        @Nonnull AdBidEvent bidding,
        int maxDiff
    ) {
        super(pool, signer, bidding, maxDiff);
        this.appKey = appKey;
    }

    @Override
    protected void onEvent(AdNegotiationEvent event) {
        if (isClosed()) return;
        if (event instanceof AdAcceptOfferEvent) {
            // show ad and request payment
            AdAcceptOfferEvent acceptEvent = (AdAcceptOfferEvent) event;
            if (
                acceptEvent.getExpiration() == null ||
                !acceptEvent.getExpiration().isAfter(Instant.now()) ||
                acceptEvent.getExpiration().isAfter(acceptEvent.getCreatedAt().plus(getBidEvent().getHoldTime()))
            ) return;
            int difficulty = acceptEvent.getRequestedDifficultyToRespond();
            if (difficulty < 0 || !tryMarkAccepted()) return;
            for (Listener listener : getListeners()) {
                if (listener instanceof OfferListener) ((OfferListener) listener).onDifficulty(this, difficulty);
            }
            if (difficulty > maxDifficulty()) {
                bail(AdBailEvent.Reason.CANCELLED);
                close();
                return;
            }
            paymentDifficulty = difficulty;
            setDeadline(acceptEvent.getExpiration());
            logger.fine("Received accept offer event: " + acceptEvent.getId() + " for bidding: " + getBidEvent().getId());
            AtomicBoolean done = new AtomicBoolean(false);
            for (Listener listener : getListeners()) {
                if (listener instanceof OfferListener) {
                    ((OfferListener) listener).showAd(
                            this,
                            acceptEvent,
                            msg -> {
                                if (!done.getAndSet(true)) {
                                    logger.fine(
                                        "Ad was shown " +
                                        msg +
                                        " for bidding: " +
                                        getBidEvent().getId() +
                                        " ... requesting payment"
                                    );
                                    requestPayment(msg).catchException(error -> close());
                                }
                            }
                        );
                }
            }
        } else if (event instanceof AdPayoutEvent) {
            //  notify listeners
            AdPayoutEvent payoutEvent = (AdPayoutEvent) event;
            logger.fine("Received payout event: " + payoutEvent.getId() + " for bidding: " + getBidEvent().getId());
            for (Listener listener : getListeners()) {
                if (listener instanceof OfferListener) {
                    ((OfferListener) listener).verifyPayout(this, payoutEvent);
                }
            }
        }
    }

    /**
     * Make an offer for the bid associated with this negotiation handler.
     * @return an AsyncTask that resolves to the AdOfferEvent created for the offer
     */
    public AsyncTask<Void> makeOffer() {
        logger.fine("Making an offer for bidding: " + getBidEvent().getId());
        return getSigner()
            .getPublicKey()
            .compose(pubkey -> {
                if (pubkey.equals(getBidEvent().getPubkey())) {
                    throw new IllegalArgumentException("You cannot offer to yourself");
                }
                AdOfferEvent.OfferBuilder builder = new AdOfferEvent.OfferBuilder(appKey);
                builder.withExpiration(Instant.now().plus(getBidEvent().getHoldTime()));
                return builder.build(getSigner(), getBidEvent());
            })
            .compose(sevent -> {
                logger.fine("Sending offer event for bid: " + getBidEvent().getId() + ": " + sevent);

                // initialize with this offer
                open(sevent);
                return getPool()
                    .publish(sevent)
                    .compose(AsyncTask::allSettled)
                    .then(NegotiationHandler::requireRelayAcknowledgement);
            });
    }

    /**
     * Request a payment for the bidding associated with this negotiation handler.
     * @param message a message to include in the payment request event
     * @return an AsyncTask that will complete when the payment request event is published
     */
    protected AsyncTask<Void> requestPayment(String message) {
        if (isClosed() || !getDeadline().isAfter(Instant.now()) || !paymentRequested.compareAndSet(false, true)) {
            return AsyncTask.failed(new IllegalStateException("Inactive or already submitted offer"));
        }
        for (Listener listener : getListeners()) {
            if (listener instanceof OfferListener) ((OfferListener) listener).onRequestingPayment(this);
        }
        logger.fine("Requesting payment for bidding: " + getBidEvent().getId() + " with message: " + message);
        AdPaymentRequestEvent.PaymentRequestBuilder builder = new AdPaymentRequestEvent.PaymentRequestBuilder();

        builder.withExpiration(getDeadline());

        builder.withMessage(message);

        return builder
            .build(getSigner(), getOffer(), paymentDifficulty)
            .compose(sevent -> {
                if (isClosed() || !getDeadline().isAfter(Instant.now())) throw new IllegalStateException("Offer expired");
                logger.fine("Sending payment request event for bid: " + getBidEvent().getId() + ": " + sevent);
                return getPool().publish(sevent).compose(OffererNegotiationHandler::firstAcknowledgement);
            })
            .then(ignored -> {
                if (isClosed()) return null;
                try {
                    for (Listener listener : getListeners()) {
                        if (listener instanceof OfferListener) ((OfferListener) listener).onPaymentPublished(this);
                    }
                } finally {
                    // The client is done. Only the delegate needs to track the conversion.
                    close();
                }
                return null;
            });
    }

    /** A slow secondary relay must not hold an already delivered request open. */
    private static AsyncTask<Void> firstAcknowledgement(List<AsyncTask<NostrMessageAck>> replies) {
        if (replies.isEmpty()) return AsyncTask.failed(
            new IllegalStateException("No relay acknowledged the negotiation event")
        );
        return NGEPlatform
            .get()
            .wrapPromise((resolve, reject) -> {
                AtomicInteger remaining = new AtomicInteger(replies.size());
                Runnable failed = () -> {
                    if (remaining.decrementAndGet() == 0) reject.accept(
                        new IllegalStateException("No relay acknowledged the negotiation event")
                    );
                };
                for (AsyncTask<NostrMessageAck> reply : replies) {
                    reply
                        .then(ack -> {
                            if (ack.getStatus() == NostrMessageAck.Status.SUCCESS) {
                                if (remaining.getAndSet(0) > 0) resolve.accept(null);
                            } else failed.run();
                            return null;
                        })
                        .catchException(error -> failed.run());
                }
            });
    }
}
