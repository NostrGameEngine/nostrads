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

package org.ngengine.nostrads.client.services.display;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import java.util.Collection;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.ngengine.nostr4j.NostrPool;
import org.ngengine.nostr4j.keypair.NostrPublicKey;
import org.ngengine.nostr4j.signer.NostrSigner;
import org.ngengine.nostrads.client.negotiation.NegotiationHandler;
import org.ngengine.nostrads.client.negotiation.OffererNegotiationHandler;
import org.ngengine.nostrads.client.negotiation.OffererNegotiationHandler.OfferListener;
import org.ngengine.nostrads.client.services.AbstractAdService;
import org.ngengine.nostrads.client.services.PenaltyStorage;
import org.ngengine.nostrads.client.services.display.fun.CompletedCallback;
import org.ngengine.nostrads.client.services.display.fun.RefreshAdspaceCallback;
import org.ngengine.nostrads.client.services.display.fun.ShowCallback;
import org.ngengine.nostrads.protocol.AdBidEvent;
import org.ngengine.nostrads.protocol.negotiation.AdAcceptOfferEvent;
import org.ngengine.nostrads.protocol.negotiation.AdBailEvent;
import org.ngengine.nostrads.protocol.negotiation.AdBailEvent.Reason;
import org.ngengine.nostrads.protocol.negotiation.AdOfferEvent;
import org.ngengine.nostrads.protocol.negotiation.AdPayoutEvent;
import org.ngengine.nostrads.protocol.types.AdTaxonomy;
import org.ngengine.platform.AsyncTask;
import org.ngengine.platform.NGEPlatform;

/**
 * Client for displaying ads from the Ad network.
 */
public class AdsDisplayClient extends AbstractAdService {

    private static final Logger logger = Logger.getLogger(AdsDisplayClient.class.getName());

    private final Map<String, RankedAd> bidsCache = new WeakHashMap<>();
    private final Map<Adspace, RankedAdsQueue> queues = new ConcurrentHashMap<>();
    private final PenaltyStorage penaltyStorage;
    private final ImageOrigins imageOrigins;
    private final RefreshAdspaceCallback refreshCallback;

    /**
     * Constructor for AdsDisplayClient.
     * @param pool the NostrPool to use for network operations
     * @param signer the NostrSigner to use for signing events
     * @param taxonomy the AdTaxonomy to use for categorizing ads (null to instantiate a default taxonomy)
     * @param penaltyStorage the PenaltyStorage to use for ranking advertisers and delegates
     */
    public AdsDisplayClient(
        @Nonnull NostrPool pool,
        @Nonnull NostrSigner signer,
        @Nullable AdTaxonomy taxonomy,
        @Nonnull PenaltyStorage penaltyStorage,
        @Nonnull RefreshAdspaceCallback refreshCallback
    ) {
        this(pool, signer, taxonomy, penaltyStorage, refreshCallback, ImageOrigins.DEFAULTS);
    }

    /**
     * Creates a client with a replacement list of trusted HTTPS image origins.
     * Pass an empty collection to accept only text ads.
     */
    public AdsDisplayClient(
        @Nonnull NostrPool pool,
        @Nonnull NostrSigner signer,
        @Nullable AdTaxonomy taxonomy,
        @Nonnull PenaltyStorage penaltyStorage,
        @Nonnull RefreshAdspaceCallback refreshCallback,
        @Nonnull Collection<String> allowedImageOrigins
    ) {
        this(pool, signer, taxonomy, penaltyStorage, refreshCallback, new ImageOrigins(allowedImageOrigins));
    }

    /**
     * Creates a client using an existing, immutable image policy.
     */
    public AdsDisplayClient(
        @Nonnull NostrPool pool,
        @Nonnull NostrSigner signer,
        @Nullable AdTaxonomy taxonomy,
        @Nonnull PenaltyStorage penaltyStorage,
        @Nonnull RefreshAdspaceCallback refreshCallback,
        @Nonnull ImageOrigins imageOrigins
    ) {
        super(pool, signer, taxonomy);
        this.imageOrigins = java.util.Objects.requireNonNull(imageOrigins);
        this.penaltyStorage = penaltyStorage;
        this.refreshCallback = refreshCallback;
        startService();
    }

    public ImageOrigins getImageOrigins() {
        return imageOrigins;
    }

    /**
     * Register an adspace for displaying ads.
     * If two adspaces are equals, they will share the same queue of bids.
     * @param adspace the adspace to register
     */
    public RankedAdsQueue registerAdspace(Adspace adspace) {
        return queues.compute(
            adspace,
            (k, v) -> {
                if (v == null) {
                    return new RankedAdsQueue(getTaxonomy(), getPool(), penaltyStorage, bidsCache, adspace, imageOrigins);
                } else {
                    v.refs.incrementAndGet();
                    return v;
                }
            }
        );
    }

    /**
     * Unregister an adspace.
     * @param adspace the adspace to unregister
     */
    public void unregisterAdspace(Adspace adspace) {
        queues.computeIfPresent(
            adspace,
            (k, v) -> {
                if (v.refs.decrementAndGet() <= 0) {
                    return null; // Remove the adspace if no more references
                } else {
                    return v;
                }
            }
        );
    }

    /**
     * Listener for handling ad negotiation lifecycle.
     */
    private class Listener implements OfferListener {

        private volatile boolean requestedPayment;
        private volatile boolean published;
        private volatile boolean refused;
        private volatile boolean localBail;
        private volatile boolean remoteBail;
        private Function<AdBidEvent, Boolean> tryNext;
        private volatile boolean switched;
        private boolean newChallenge;
        private Function<AdBidEvent, Boolean> tryAlternative;
        private final ShowCallback showAd;
        private final RefreshAdspaceCallback invalidate;
        private final CompletedCallback completedCallback;

        Listener(ShowCallback showAd, RefreshAdspaceCallback invalidate, CompletedCallback completedCallback) {
            this.showAd = showAd;
            this.invalidate = invalidate;
            this.completedCallback = completedCallback;
        }

        @Override
        public void verifyPayout(NegotiationHandler neg, AdPayoutEvent event) {
            logger.finer("Received payout event: " + event.getId() + " for bidding: " + neg.getBidEvent().getId());
            if (requestedPayment) neg.markCompleted();
        }

        @Override
        public void onRequestingPayment(NegotiationHandler neg) {
            requestedPayment = true;
            penaltyStorage.interacted(neg.getBidEvent());
        }

        @Override
        public void onPaymentPublished(NegotiationHandler neg) {
            published = true;
        }

        @Override
        public void onDifficulty(NegotiationHandler neg, int difficulty) {
            penaltyStorage.accepted(neg.getBidEvent());
            newChallenge = penaltyStorage.rememberWork(neg.getBidEvent(), difficulty);
        }

        @Override
        public void onBail(NegotiationHandler neg, AdBailEvent event, boolean initiatedByCounterparty) {
            if (initiatedByCounterparty) {
                remoteBail = true;
                refused = requestedPayment;
            } else {
                localBail = event.getReason() != Reason.EXPIRED;
            }
        }

        @Override
        public void showAd(NegotiationHandler neg, AdAcceptOfferEvent acp, Consumer<String> notifyShown) {
            if (newChallenge && tryAlternative != null && tryAlternative.apply(neg.getBidEvent())) {
                switched = true;
                neg.bail(Reason.CANCELLED);
                unregisterNegotiation(neg);
                return;
            }
            neg.markAccepted();
            AdOfferEvent offer = acp.getOffer();
            if (offer == null) return;
            try {
                this.showAd.apply(neg.getBidEvent(), offer)
                    .then(result -> {
                        if (!Boolean.TRUE.equals(result)) {
                            neg.bail(Reason.ACTION_INCOMPLETE);
                            return null;
                        }
                        if (neg.isClosed()) return null;
                        notifyShown.accept("Ad clicked");
                        return null;
                    })
                    .catchException(ex -> {
                        neg.bail(Reason.ACTION_INCOMPLETE);
                    });
            } catch (Exception ex) {
                neg.bail(Reason.ACTION_INCOMPLETE);
            }
        }

        @Override
        public void onClose(NegotiationHandler neg, AdOfferEvent offer) {
            if (offer == null || switched) return;
            boolean timedOut = !remoteBail && !localBail && !isClosed() && !neg.isAccepted();
            if (remoteBail && !neg.isAccepted()) penaltyStorage.declined(neg.getBidEvent());
            if (refused || timedOut) penaltyStorage.failed(neg.getBidEvent(), refused);
            if (
                !neg.isAccepted() &&
                (remoteBail || timedOut) &&
                !isClosed() &&
                tryNext != null &&
                tryNext.apply(neg.getBidEvent())
            ) {
                switched = true;
                return;
            }
            boolean delivered = !refused && (published || neg.isCompleted());
            if (completedCallback != null) {
                completedCallback.accept(neg, offer, delivered, delivered ? "Payment request submitted" : "Negotiation closed");
            }
            if (!delivered) {
                invalidate.accept(neg, offer, "negotiation closed");
            }
        }
    }

    /**
     * Load the best next ad for the given adspace.
     * @param adspace the adspace to load the next ad for
     */
    public AsyncTask<AdBidEvent> loadNextAd(
        Adspace adspace,
        int width,
        int height,
        Function<AdBidEvent, AsyncTask<Boolean>> filter,
        ShowCallback showCallback,
        CompletedCallback completedCallback
    ) {
        if (isClosed()) throw new IllegalStateException("AdClient is closing");
        return NGEPlatform
            .get()
            .wrapPromise((res, rej) -> {
                executor
                    .run(() -> {
                        RankedAdsQueue queue = queues.get(adspace);
                        if (queue == null) {
                            throw new IllegalStateException("Adspace not registered: " + adspace);
                        }
                        java.util.function.Predicate<AdBidEvent> allowed = bid -> {
                            try {
                                return filter.apply(bid).await();
                            } catch (Exception e) {
                                logger.log(Level.WARNING, "Could not check placement eligibility", e);
                                return false;
                            }
                        };
                        penaltyStorage.ready().await();
                        RankedAd selected = queue.get(width, height, allowed);
                        if (selected == null) throw new IllegalStateException("No ads available for adspace: " + adspace);
                        select(
                            selected,
                            queue,
                            adspace,
                            width,
                            height,
                            allowed,
                            showCallback,
                            completedCallback,
                            res,
                            rej,
                            true
                        );
                        return null;
                    })
                    .catchException(ex -> {
                        rej.accept(ex);
                    });
            });
    }

    private void select(
        RankedAd candidate,
        RankedAdsQueue queue,
        Adspace space,
        int width,
        int height,
        java.util.function.Predicate<AdBidEvent> allowed,
        ShowCallback show,
        CompletedCallback completed,
        Consumer<AdBidEvent> resolve,
        Consumer<Throwable> reject,
        boolean allowSwitch
    ) {
        AdBidEvent ad = candidate.get().clone();
        Listener listener = new Listener(
            (bid, offer) -> {
                queue.selected(bid);
                ad.linkOffer(offer);
                return show
                    .apply(bid, offer)
                    .then(result -> {
                        if (Boolean.TRUE.equals(result)) resolve.accept(ad); else reject.accept(
                            new IllegalStateException("Ad display rejected by user")
                        );
                        return result;
                    });
            },
            (neg, offer, reason) -> {
                refreshCallback.accept(neg, offer, reason);
                reject.accept(new IllegalStateException("Ad negotiation failed: " + reason));
            },
            completed
        );
        if (allowSwitch) {
            listener.tryNext =
                current -> {
                    RankedAd alternative = queue.get(
                        width,
                        height,
                        bid -> !bid.getId().equals(current.getId()) && allowed.test(bid),
                        false
                    );
                    if (alternative == null) return false;
                    select(alternative, queue, space, width, height, allowed, show, completed, resolve, reject, false);
                    return true;
                };
            // Only one speculative switch. Keep a challenged offer if it is the only eligible one.
            listener.tryAlternative =
                current -> {
                    RankedAd alternative = queue.get(
                        width,
                        height,
                        bid ->
                            !bid.getDelegate().equals(current.getDelegate()) &&
                            !penaltyStorage.requiresWork(bid) &&
                            allowed.test(bid),
                        false
                    );
                    if (alternative == null) return false;
                    select(alternative, queue, space, width, height, allowed, show, completed, resolve, reject, false);
                    return true;
                };
        }
        openNegotiation(space.getAppKey(), ad, listener)
            .compose(neg ->
                ((OffererNegotiationHandler) neg).makeOffer()
                    .catchException(error -> {
                        listener.localBail = true;
                        unregisterNegotiation(neg);
                    })
            )
            .catchException(error -> {
                if (listener.switched) return;
                candidate.recordError();
                reject.accept(error);
            });
    }

    /**
     * Open a negotiation for the given bid event manually.
     * This is not needed when using loadNextAd, but can be used to handle
     * bids and offers manually by calling {@link OffererNegotiationHandler#makeOffer()} on the negotiation handler returned.
     *
     *
     * @param listener the listener to notify when the negotiation is ready, can be null
     * @return an AsyncTask that will complete with the AdOffererNegotiationHandler instance
     * @throws IllegalStateException if the AdClient is closing
     * @throws IllegalArgumentException if the event is not a valid AdBidEvent
     */
    public AsyncTask<NegotiationHandler> openNegotiation(
        NostrPublicKey appKey,
        AdBidEvent bid,
        OffererNegotiationHandler.OfferListener listener
    ) {
        if (isClosed()) {
            throw new IllegalStateException("AdClient is closing");
        }
        if (!imageOrigins.accepts(bid)) {
            return AsyncTask.failed(new IllegalArgumentException("Unsupported image origin"));
        }
        OffererNegotiationHandler negotiation = new OffererNegotiationHandler(
            appKey,
            getPool(),
            getSigner(),
            bid,
            getMaxDiff()
        );

        return penaltyStorage
            .initialized()
            .then(ignored -> {
                if (listener != null) negotiation.addListener(listener);
                registerNegotiation(negotiation, bid.getDelegate());
                if (isCancelled(bid)) {
                    unregisterNegotiation(negotiation);
                    throw new IllegalStateException("Cannot negotiate a cancelled bid");
                }
                return negotiation;
            });
    }
}
