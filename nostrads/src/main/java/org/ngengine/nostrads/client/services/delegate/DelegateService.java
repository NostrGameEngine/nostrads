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

package org.ngengine.nostrads.client.services.delegate;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.ngengine.bolt11.Bolt11NetworkType;
import org.ngengine.lnurl.LnUrl;
import org.ngengine.lnurl.LnUrlPay;
import org.ngengine.nostr4j.NostrFilter;
import org.ngengine.nostr4j.NostrPool;
import org.ngengine.nostr4j.NostrRelay;
import org.ngengine.nostr4j.NostrSubscription;
import org.ngengine.nostr4j.event.SignedNostrEvent;
import org.ngengine.nostr4j.keypair.NostrPublicKey;
import org.ngengine.nostr4j.nip01.Nip01;
import org.ngengine.nostr4j.signer.NostrSigner;
import org.ngengine.nostrads.client.negotiation.DelegateNegotiationHandler;
import org.ngengine.nostrads.client.negotiation.DelegateNegotiationHandler.AdvListener;
import org.ngengine.nostrads.client.negotiation.DelegateNegotiationHandler.NotifyPayout;
import org.ngengine.nostrads.client.negotiation.InvoiceValidator;
import org.ngengine.nostrads.client.negotiation.LnUrlInvoiceRequest;
import org.ngengine.nostrads.client.negotiation.NegotiationHandler;
import org.ngengine.nostrads.client.services.AbstractAdService;
import org.ngengine.nostrads.client.services.PenaltyStorage;
import org.ngengine.nostrads.protocol.AdBidEvent;
import org.ngengine.nostrads.protocol.AdProfileMetadata;
import org.ngengine.nostrads.protocol.negotiation.AdBailEvent;
import org.ngengine.nostrads.protocol.negotiation.AdNegotiationEvent;
import org.ngengine.nostrads.protocol.negotiation.AdOfferEvent;
import org.ngengine.nostrads.protocol.negotiation.AdPaymentRequestEvent;
import org.ngengine.nostrads.protocol.types.AdTaxonomy;
import org.ngengine.platform.AsyncTask;
import org.ngengine.platform.NGEPlatform;
import org.ngengine.platform.NGEUtils;
import org.ngengine.platform.VStore;
import org.ngengine.wallets.PayResponse;
import org.ngengine.wallets.nip47.NWCUri;

public class DelegateService extends AbstractAdService implements ClickReceiver {

    private static final Logger logger = Logger.getLogger(DelegateService.class.getName());
    private final BiFunction<DelegateNegotiationHandler, AdOfferEvent, AsyncTask<Boolean>> filterNegotiations;
    private final Function<AdBidEvent, AsyncTask<Boolean>> filterBids;
    private final Tracker tracker;
    private long minFeeMsats = 0;
    private double percentFee = 0;
    private long maxFeeMsats = 10000;
    private long maxRoutingFeeMsats = 10000;
    private LnUrl feeCollector = null;
    private Bolt11NetworkType invoiceNetwork = Bolt11NetworkType.MAINNET;
    private final Map<String, BoundBid> negotiationListeners = new ConcurrentHashMap<>();
    private final Map<String, PendingBid> pendingBids = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> seenOffersByBid = new ConcurrentHashMap<>();
    private final Map<String, Integer> inFlightOffersByBid = new ConcurrentHashMap<>();
    private final Map<String, SignedNostrEvent> currentBidRevisions = new HashMap<>();
    private volatile int maxTrackedBidsPerAdvertiser;
    private volatile int minBidDifficulty = AdProfileMetadata.DEFAULT_BID_DIFFICULTY;

    public void setMinBidDifficulty(int bits) {
        if (bits < 1 || bits > AdProfileMetadata.MAX_BID_DIFFICULTY) throw new IllegalArgumentException(
            "Invalid bid difficulty"
        );
        minBidDifficulty = bits;
    }

    private static final int MAX_IN_FLIGHT_OFFERS_PER_BID = 8;
    private static final int MAX_SEEN_OFFERS_PER_BID = 256;
    private static final int MAX_RECOVERY_EVENTS = 20_000;
    private final Map<String, SignedNostrEvent> persistedBids = new LinkedHashMap<>();
    private VStore bidStateStore;
    private ClickConfirmationStore clickConfirmations;
    private boolean clickConfirmationEnabled;
    private volatile boolean listeningReady;
    private volatile AsyncTask<Void> clickRecoveryReady = AsyncTask.completed(null);

    public void setClickConfirmationStore(VStore store, boolean enabled) throws Exception {
        ClickConfirmationStore configured = new ClickConfirmationStore(Objects.requireNonNull(store));
        clickConfirmations.close();
        clickConfirmations = configured;
        clickConfirmationEnabled = enabled;
    }

    private AdBidEvent confirmationBid(String bidId, String offerId) {
        if (!clickConfirmationEnabled) throw new IllegalArgumentException("Click confirmation is disabled");
        clickConfirmations.requireActive(bidId, offerId);
        BoundBid bound = negotiationListeners.get(bidId);
        if (bound != null && isActiveBid(bound) && bound.bidEvent().requiresClickConfirmation()) return bound.bidEvent();
        SignedNostrEvent saved;
        synchronized (this) {
            saved = listeningReady ? null : persistedBids.get(bidId);
        }
        if (saved != null) {
            AdBidEvent bid = new AdBidEvent(getTaxonomy(), saved);
            if (bid.isValid() && bid.requiresClickConfirmation() && !isCancelled(bid)) return bid;
        }
        throw new IllegalArgumentException("Unknown confirmation campaign");
    }

    public String confirmationRevision(String author, String creative, String offerId) throws Exception {
        AdBidEvent bid = confirmationBid(clickConfirmations.revision(offerId), offerId);
        if (bid == null || !author.equals(bid.getPubkey().asHex()) || !creative.equals(bid.getAdId())) {
            throw new IllegalArgumentException("Unknown creative");
        }
        return bid.getId();
    }

    public AsyncTask<String> getClickConfirmationSecret(String bidId, String offerId) {
        try {
            AdBidEvent bid = confirmationBid(bidId, offerId);
            return bid
                .getDecryptedDelegatePayload(getSigner())
                .then(payload -> {
                    String secret = NGEUtils.safeString(payload.get("confirmationSecret"));
                    if (!secret.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Invalid confirmation secret");
                    return secret;
                });
        } catch (Exception error) {
            return AsyncTask.failed(error);
        }
    }

    public void confirmClick(String bidId, String offerId) {
        confirmationBid(bidId, offerId);
        clickConfirmations.confirm(bidId, offerId);
    }

    private void configurePaymentGate(DelegateNegotiationHandler negotiation, AdOfferEvent offer) {
        Instant recoveredDeadline = negotiation.getDeadline();
        negotiation.setPaymentGate(request ->
            clickRecoveryReady.compose(ignored -> {
                AdBidEvent bid = negotiation.getBidEvent();
                if (bid.requiresClickConfirmation()) {
                    Instant deadline = negotiation.isRecoveringPayment()
                        ? recoveredDeadline
                        : Instant.now().plus(bid.getConversionWindow());
                    negotiation.setDeadline(deadline);
                }
                return clickConfirmations.awaitPayment(bid.getId(), offer.getId(), request, negotiation.getDeadline());
            })
        );
    }

    @SuppressWarnings("unchecked")
    private void recoverPendingClicks() throws Exception {
        AtomicReference<Consumer<Void>> complete = new AtomicReference<>();
        AtomicReference<Consumer<Throwable>> fail = new AtomicReference<>();
        clickRecoveryReady =
            NGEPlatform
                .get()
                .wrapPromise((resolve, reject) -> {
                    complete.set(resolve);
                    fail.set(reject);
                });
        try {
            Map<String, DelegateNegotiationHandler> restored = new LinkedHashMap<>();
            Map<String, SignedNostrEvent> latest = new HashMap<>();
            Set<String> journalled = new HashSet<>();
            List<NostrFilter> filters = new ArrayList<>();
            String delegateKey = getSigner().getPublicKey().await().asHex();
            List<Map<String, Object>> pending = clickConfirmations.recoverable();
            // Older journals can contain offers recorded before they passed the capacity checks.
            pending.sort(Comparator.comparing(entry -> !(entry.get("request") instanceof Map<?, ?>)));
            for (Map<String, Object> entry : pending) {
                String bidId = NGEUtils.safeString(entry.get("bid"));
                BoundBid bound = negotiationListeners.get(bidId);
                if (bound == null || !isActiveBid(bound)) continue;
                SignedNostrEvent savedOffer = new SignedNostrEvent((Map<String, Object>) entry.get("offer"));
                if (!savedOffer.verify()) throw new IllegalStateException("Invalid saved offer signature");
                // The original reservation can have expired while a signed interaction remains payable.
                boolean submitted = entry.get("request") instanceof Map<?, ?>;
                AdOfferEvent offer = submitted
                    ? new AdOfferEvent(getSigner(), savedOffer, Map.of("type", "offer"))
                    : AdNegotiationEvent.<AdOfferEvent>cast(getSigner(), savedOffer, null).await();
                if (
                    !bidId.equals(savedOffer.getFirstTagFirstValue("d")) ||
                    !getSigner().getPublicKey().await().asHex().equals(savedOffer.getFirstTagFirstValue("p"))
                ) {
                    throw new IllegalStateException("Saved offer does not belong to this campaign and delegate");
                }
                List<NostrPublicKey> viewers = bound.bidEvent().getTargetedOfferers();
                List<NostrPublicKey> apps = bound.bidEvent().getTargetedApps();
                if (
                    (viewers != null && !viewers.contains(offer.getPubkey())) ||
                    (apps != null && !apps.contains(offer.getAppPubkey()))
                ) continue;
                String address = NGEUtils.safeString(entry.get("payout"));
                if (address.isEmpty() || address.length() > 2048) throw new IllegalStateException(
                    "Invalid saved payout address"
                );
                LnUrl lnurl = new LnUrl(address);
                DelegateNegotiationHandler negotiation = new DelegateNegotiationHandler(
                    lnurl,
                    getPool(),
                    getSigner(),
                    bound.bidEvent(),
                    getMaxDiff(),
                    invoiceNetwork
                );
                if (!filterNegotiations.apply(negotiation, offer).await()) continue;
                negotiation.setDeadline(Instant.ofEpochSecond(NGEUtils.safeLong(entry.get("expires"))));
                negotiation.setPaymentDifficulty(((Number) entry.getOrDefault("difficulty", 0)).intValue());
                negotiation.open(offer);
                negotiation.markAccepted();
                configurePaymentGate(negotiation, offer);
                try {
                    registerNegotiation(negotiation, offer.getPubkey());
                } catch (NegotiationCapacityException full) {
                    logger.warning("Skipping excess pending offer during recovery: " + offer.getId());
                    negotiation.close();
                    continue;
                }
                negotiation.addListener(bound.listener());
                restored.put(offer.getId(), negotiation);
                if (!submitted) filters.add(
                    new NostrFilter()
                        .withKind(AdNegotiationEvent.KIND)
                        .withTag("d", offer.getId())
                        .withTag("p", delegateKey)
                        .withAuthor(offer.getPubkey())
                        .since(offer.getCreatedAt())
                        .until(Instant.now())
                );
                if (entry.get("request") instanceof Map<?, ?>) {
                    SignedNostrEvent request = new SignedNostrEvent((Map<String, Object>) entry.get("request"));
                    if (
                        !request.verify() ||
                        !request.getPubkey().equals(offer.getPubkey()) ||
                        !delegateKey.equals(request.getFirstTagFirstValue("p")) ||
                        !offer.getId().equals(request.getFirstTagFirstValue("d")) ||
                        request.getKind() != AdNegotiationEvent.KIND
                    ) throw new IllegalStateException("Invalid saved payment request");
                    journalled.add(offer.getId());
                    latest.put(offer.getId(), request);
                }
            }
            if (restored.isEmpty()) {
                complete.get().accept(null);
                return;
            }
            if (!filters.isEmpty()) for (SignedNostrEvent event : fetchComplete(filters, MAX_RECOVERY_EVENTS, true)) {
                String offerId = event.getFirstTagFirstValue("d");
                DelegateNegotiationHandler negotiation = restored.get(offerId);
                if (
                    negotiation == null ||
                    !event.verify() ||
                    !negotiation.getOffer().getPubkey().equals(event.getPubkey()) ||
                    !delegateKey.equals(event.getFirstTagFirstValue("p"))
                ) continue;
                if (journalled.contains(offerId)) continue;
                SignedNostrEvent previous = latest.get(offerId);
                if (
                    previous == null ||
                    event.getCreatedAt().isAfter(previous.getCreatedAt()) ||
                    (event.getCreatedAt().equals(previous.getCreatedAt()) && event.getId().compareTo(previous.getId()) < 0)
                ) {
                    latest.put(offerId, event);
                }
            }
            for (Map.Entry<String, DelegateNegotiationHandler> entry : restored.entrySet()) {
                DelegateNegotiationHandler negotiation = entry.getValue();
                SignedNostrEvent event = latest.get(entry.getKey());
                if (event != null) {
                    try {
                        if (journalled.contains(entry.getKey())) {
                            negotiation.resumePayment(event);
                            continue;
                        }
                        AdNegotiationEvent decoded = AdNegotiationEvent
                            .cast(getSigner(), event, negotiation.getOffer())
                            .await();
                        decoded.checkValid();
                        if (decoded instanceof AdBailEvent) negotiation.close(); else negotiation.onEvent(event);
                    } catch (Exception invalid) {
                        logger.log(Level.WARNING, "Discarding invalid recovered negotiation", invalid);
                        negotiation.close();
                    }
                } else if (!negotiation.isClosed() && negotiation.getDeadline().isAfter(Instant.now())) {
                    negotiation.acceptOffer(negotiation.getOffer()).await();
                }
            }
            complete.get().accept(null);
        } catch (Exception error) {
            fail.get().accept(error);
            throw error;
        }
    }

    public static class BoundBid {

        @Nonnull
        private final AdBidEvent bidEvent;

        @Nonnull
        private final Listener listener;

        public BoundBid(@Nonnull AdBidEvent bidEvent, @Nonnull Listener listener) {
            this.bidEvent = bidEvent;
            this.listener = listener;
        }

        public @Nonnull AdBidEvent bidEvent() {
            return bidEvent;
        }

        public @Nonnull Listener listener() {
            return listener;
        }

        public void close() {
            listener.close();
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (o == null || getClass() != o.getClass()) return false;
            BoundBid boundBid = (BoundBid) o;
            return Objects.equals(bidEvent, boundBid.bidEvent) && Objects.equals(listener, boundBid.listener);
        }

        @Override
        public int hashCode() {
            return Objects.hash(bidEvent, listener);
        }

        @Override
        public String toString() {
            return "BoundBid[bidEvent=" + bidEvent + ", listener=" + listener + "]";
        }
    }

    public DelegateService(
        @Nonnull NostrPool pool,
        @Nonnull NostrSigner signer,
        @Nullable AdTaxonomy taxonomy,
        @Nullable BiFunction<DelegateNegotiationHandler, AdOfferEvent, AsyncTask<Boolean>> filterNegotiations,
        @Nullable Function<AdBidEvent, AsyncTask<Boolean>> filterBids,
        @Nonnull PenaltyStorage penaltyStorage,
        @Nonnull Tracker tracker
    ) {
        super(pool, signer, taxonomy);
        this.tracker = tracker;
        try {
            clickConfirmations = new ClickConfirmationStore(null);
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
        Logger.getLogger("org.ngengine.wallets.nip47.NWCWallet").setLevel(Level.WARNING);
        this.filterNegotiations =
            filterNegotiations != null
                ? filterNegotiations
                : (neg, offer) -> NGEPlatform.get().wrapPromise((res, rej) -> res.accept(true));
        this.filterBids =
            filterBids != null ? filterBids : bid -> NGEPlatform.get().wrapPromise((res, rej) -> res.accept(true));
        registerCloser(() -> {
            negotiationListeners.values().forEach(BoundBid::close);
            negotiationListeners.clear();
            pendingBids.clear();
            clickConfirmations.close();
        });
        startService();
    }

    public void setFee(long minFeeMsats, double percentFee, long maxFeeMsats, LnUrl collector) {
        if (minFeeMsats < 0 || !Double.isFinite(percentFee) || percentFee < 0 || percentFee > 1 || maxFeeMsats < minFeeMsats) {
            throw new IllegalArgumentException("Invalid fee values");
        }
        this.minFeeMsats = minFeeMsats;
        this.percentFee = percentFee;
        this.maxFeeMsats = maxFeeMsats;
        this.feeCollector = collector;
    }

    public void setInvoiceNetwork(@Nonnull Bolt11NetworkType invoiceNetwork) {
        this.invoiceNetwork = Objects.requireNonNull(invoiceNetwork);
    }

    public void setMaxRoutingFeeMsats(long maxRoutingFeeMsats) {
        if (maxRoutingFeeMsats < 0) throw new IllegalArgumentException("Maximum routing fee cannot be negative");
        this.maxRoutingFeeMsats = maxRoutingFeeMsats;
    }

    /**
     * Sets the maximum number of tracked campaigns per advertiser, including pending campaigns.
     */
    public void setMaxTrackedBidsPerAdvertiser(int maximum) {
        if (maximum < 0) throw new IllegalArgumentException("Negative creative limit");
        maxTrackedBidsPerAdvertiser = maximum;
    }

    public void setCancellationStore(@Nonnull VStore store) throws Exception {
        configureCancellationStore(store);
        bidStateStore = store;
        if (!store.exists("nostrads/accepted-bids").await()) return;
        Map<String, Object> saved = NGEPlatform
            .get()
            .fromJSON(new String(store.readFully("nostrads/accepted-bids").await(), StandardCharsets.UTF_8), Map.class);
        for (Map.Entry<String, Object> entry : saved.entrySet()) {
            if (!(entry.getValue() instanceof Map<?, ?>)) continue;
            @SuppressWarnings("unchecked")
            Map<String, Object> raw = (Map<String, Object>) entry.getValue();
            SignedNostrEvent event = new SignedNostrEvent(raw);
            persistedBids.put(entry.getKey(), event);
            rememberCurrentRevision(event);
        }
    }

    public AsyncTask<Void> listen(Instant since) throws Exception {
        if (since == null) {
            since = Instant.now().minus(Duration.ofMinutes(5));
        }

        String pubkeyHex = getSigner().getPublicKey().await().asHex();
        Instant recoveryUntil = Instant.now();

        logger.info("Listening for bids since: " + since);
        NostrFilter historicalBidFilter = new NostrFilter()
            .withKind(AdBidEvent.KIND)
            .withTag("D", pubkeyHex)
            .since(since)
            .until(recoveryUntil);
        List<SignedNostrEvent> historicalBids = new ArrayList<>(fetchComplete(historicalBidFilter, MAX_RECOVERY_EVENTS, false));
        Set<String> recoveredIds = new HashSet<>();
        historicalBids.forEach(event -> recoveredIds.add(event.getId()));
        persistedBids
            .values()
            .forEach(event -> {
                if (recoveredIds.add(event.getId())) historicalBids.add(event);
            });
        historicalBids.sort(
            Comparator.comparing(SignedNostrEvent::getCreatedAt).reversed().thenComparing(SignedNostrEvent::getId)
        );

        Set<String> bidAuthors = new HashSet<>();
        Map<String, Integer> acceptedPerAuthor = new HashMap<>();
        Set<String> authoritativeCoordinates = new HashSet<>();
        List<SignedNostrEvent> validHistoricalBids = new ArrayList<>();
        for (SignedNostrEvent event : historicalBids) {
            AdBidEvent bid = new AdBidEvent(getTaxonomy(), event);
            try {
                if (!event.verify()) continue;
            } catch (Exception verificationError) {
                logger.log(Level.WARNING, "Rejected historical bid with invalid signature", verificationError);
                continue;
            }
            if (!AdBidEvent.hasWork(bid, minBidDifficulty)) continue;
            String coordinates = bidCoordinate(bid);
            if (!authoritativeCoordinates.add(coordinates) || !claimBidRevision(bid)) continue;
            if (!bid.isValid() || bid.isExpired()) {
                continue;
            }
            if (!filterBids.apply(bid).await()) {
                continue;
            }
            String author = bid.getPubkey().asHex();
            if (maxTrackedBidsPerAdvertiser > 0 && acceptedPerAuthor.getOrDefault(author, 0) >= maxTrackedBidsPerAdvertiser) {
                logger.warning("Historical bid capacity reached; ignoring additional bid: " + bid.getId());
                continue;
            }
            if (!trackCancellationTargets(bid)) continue;
            acceptedPerAuthor.put(author, acceptedPerAuthor.getOrDefault(author, 0) + 1);
            validHistoricalBids.add(event);
            bidAuthors.add(event.getPubkey().asHex());
        }
        if (!bidAuthors.isEmpty()) {
            List<String> bidIds = new ArrayList<>();
            List<String> bidCoordinates = new ArrayList<>();
            for (SignedNostrEvent bid : validHistoricalBids) {
                bidIds.add(bid.getId());
                if (bid.getCoordinates() != null) bidCoordinates.add(bid.getCoordinates().coords());
            }
            List<NostrFilter> cancellationFilters = new ArrayList<>();
            NostrFilter byId = new NostrFilter()
                .withKind(5)
                .withTag("e", bidIds.toArray(new String[0]))
                .since(since)
                .until(recoveryUntil);
            for (String author : bidAuthors) byId.withAuthor(author);
            cancellationFilters.add(byId);
            if (!bidCoordinates.isEmpty()) {
                NostrFilter byCoordinates = new NostrFilter()
                    .withKind(5)
                    .withTag("a", bidCoordinates.toArray(new String[0]))
                    .since(since)
                    .until(recoveryUntil);
                for (String author : bidAuthors) byCoordinates.withAuthor(author);
                cancellationFilters.add(byCoordinates);
            }
            List<SignedNostrEvent> cancellations = fetchComplete(cancellationFilters, MAX_CANCELLATION_TOMBSTONES, false);
            processCancellationEvents(cancellations);
        }

        for (SignedNostrEvent historicalBid : validHistoricalBids) {
            try {
                processBid(historicalBid).await();
            } catch (Exception error) {
                logger.log(Level.WARNING, "Unable to restore historical bid: " + historicalBid.getId(), error);
            }
        }

        recoverPendingClicks();

        NostrSubscription bidDelegationSub = getPool()
            .subscribe(
                new NostrFilter().withKind(AdBidEvent.KIND).withTag("D", pubkeyHex).since(recoveryUntil.minusSeconds(1))
            );
        bidDelegationSub.addEventListener(this::onNewBid);
        AsyncTask
            .any(bidDelegationSub.open())
            .catchException(ex -> {
                logger.log(Level.SEVERE, "Error opening subscription for bids", ex);
                this.close();
            });

        NostrSubscription negotiationsSub = getPool()
            .subscribe(new NostrFilter().withTag("p", pubkeyHex).withKind(AdNegotiationEvent.KIND).since(Instant.now()));

        negotiationsSub.addEventListener((s, event, stored) -> onNegotiation(event));
        negotiationsSub.open();

        registerCloser(
            NGEPlatform
                .get()
                .registerFinalizer(
                    this,
                    () -> {
                        try {
                            bidDelegationSub.close();
                        } catch (Exception e) {
                            logger.log(Level.WARNING, "Error closing bid delegation subscription", e);
                        }
                        try {
                            negotiationsSub.close();
                        } catch (Exception e) {
                            logger.log(Level.WARNING, "Error closing negotiations subscription", e);
                        }
                    }
                )
        );

        listeningReady = true;
        return NGEPlatform
            .get()
            .wrapPromise((res, rej) -> {
                registerCloser(() -> res.accept(null));
            });
    }

    private void onNegotiation(SignedNostrEvent event) {
        try {
            if (!event.verify()) {
                logger.warning("Rejected negotiation event with invalid signature: " + event.getId());
                return;
            }
        } catch (Exception verificationError) {
            logger.log(Level.WARNING, "Rejected negotiation event with invalid signature", verificationError);
            return;
        }
        String bidId = event.getFirstTagFirstValue("d");
        if (bidId == null) return;
        BoundBid b;
        synchronized (this) {
            if (isClosed()) return;
            b = negotiationListeners.get(bidId);
            if (b == null) {
                // Relays can deliver an offer while its campaign is still being written.
                PendingBid pending = pendingBids.get(bidId);
                if (pending != null) pending.defer(event);
                return;
            }
        }
        processOffer(b, event);
    }

    private void processOffer(BoundBid b, SignedNostrEvent event) {
        AdBidEvent bidEvent = b.bidEvent();
        if (!isActiveBid(b)) return;
        List<NostrPublicKey> bidTargets = bidEvent.getTargetedOfferers();
        List<NostrPublicKey> appTargets = bidEvent.getTargetedApps();
        if (bidTargets != null && !bidTargets.contains(event.getPubkey())) return;
        if (!reserveInFlightOffer(bidEvent.getId())) return;

        logger.info(b.bidEvent().getId() + " New negotiation event received: " + event.getId());
        Listener listener = b.listener();

        AdNegotiationEvent
            .cast(getSigner(), event, null)
            .then(ev -> {
                if (!(ev instanceof AdOfferEvent) || !ev.isValid() || !isActiveBid(b)) {
                    releaseInFlightOffer(bidEvent.getId());
                    return null;
                }
                if (!rememberValidOffer(bidEvent.getId(), ev.getId())) {
                    releaseInFlightOffer(bidEvent.getId());
                    return null;
                }
                logger.info(b.bidEvent().getId() + " Processing offer event: " + ev.getId());
                AdOfferEvent offer = (AdOfferEvent) ev;

                if (bidTargets != null && !bidTargets.contains(offer.getPubkey())) {
                    logger.info(
                        b.bidEvent().getId() + " Ignoring offer from non-targeted offerer: " + offer.getPubkey().asHex()
                    );
                    releaseInFlightOffer(bidEvent.getId());
                    return null;
                }

                if (appTargets != null && !appTargets.contains(offer.getAppPubkey())) {
                    logger.info(
                        b.bidEvent().getId() + " Ignoring offer from non-targeted app: " + offer.getAppPubkey().asHex()
                    );
                    releaseInFlightOffer(bidEvent.getId());
                    return null;
                }
                if (!isActiveBid(b)) {
                    releaseInFlightOffer(bidEvent.getId());
                    return null;
                }
                Nip01
                    .fetch(getPool(), offer.getAppPubkey())
                    .then(nip01 -> {
                        try {
                            if (!isActiveBid(b)) return null;
                            logger.info(b.bidEvent().getId() + " Nip01 fetched for offer: " + offer.getId() + ":" + nip01);
                            LnUrl lnurl = nip01.getPaymentAddress();

                            DelegateNegotiationHandler neg = new DelegateNegotiationHandler(
                                lnurl,
                                getPool(),
                                getSigner(),
                                bidEvent,
                                getMaxDiff(),
                                invoiceNetwork
                            );

                            // --- PAYOUT LIMIT CHECK BEFORE ACCEPTING OFFER ---
                            long maxPayouts = bidEvent.getMaxPayouts();
                            long payoutResetInterval = bidEvent.getPayoutResetInterval().getSeconds();
                            String bidId = bidEvent.getId();
                            if (bidEvent.requiresClickConfirmation() && clickConfirmations.coolingDown(bidId)) {
                                neg.bail(AdBailEvent.Reason.CANCELLED, offer);
                                releaseInFlightOffer(bidId);
                                return null;
                            }
                            if (tracker.getValue(bidEvent.getCoordinates().coords(), "payouts") >= maxPayouts) {
                                logger.warning(
                                    b.bidEvent().getId() + " Max payouts reached for bid: " + bidId + " (pre-accept)"
                                );
                                neg.bail(AdBailEvent.Reason.PAYOUT_LIMIT, offer);
                                releaseInFlightOffer(bidEvent.getId());
                                return null;
                            }

                            this.filterNegotiations.apply(neg, offer)
                                .compose(accepted -> {
                                    if (!isActiveBid(b)) return AsyncTask.completed(null);
                                    logger.info(
                                        b.bidEvent().getId() +
                                        " Negotiation filter result for offer " +
                                        offer.getId() +
                                        ": " +
                                        accepted
                                    );
                                    if (accepted) {
                                        if (!isActiveBid(b)) return AsyncTask.completed(null);
                                        neg.addListener(listener);

                                        int difficulty = bidEvent.requiresClickConfirmation()
                                            ? Math.min(
                                                getMaxDiff(),
                                                clickConfirmations.difficulty(bidId, offer.getPubkey().asHex())
                                            )
                                            : 0;
                                        neg.setPaymentDifficulty(difficulty);
                                        logger.info("Accepting offer: " + offer.getId());
                                        // Reserve capacity before persisting an accepted offer.
                                        registerNegotiation(neg, offer.getPubkey());
                                        return clickConfirmations
                                            .accept(
                                                bidId,
                                                offer,
                                                neg.getDeadline(),
                                                bidEvent.requiresClickConfirmation(),
                                                lnurl.toBech32(),
                                                difficulty
                                            )
                                            .compose(recorded -> {
                                                if (!recorded || !isActiveBid(b) || neg.isClosed()) {
                                                    unregisterNegotiation(neg);
                                                    if (recorded) clickConfirmations.finish(offer.getId(), "closed");
                                                    return AsyncTask.completed(null);
                                                }
                                                // A fast reply may arrive before the publish acknowledgement.
                                                configurePaymentGate(neg, offer);
                                                return neg
                                                    .acceptOffer(offer)
                                                    .then(ignored -> {
                                                        neg.markAccepted();
                                                        return null;
                                                    });
                                            });
                                    } else {
                                        logger.info(b.bidEvent().getId() + " Negotiation rejected by filter: " + offer.getId());
                                        neg.close();
                                    }

                                    return AsyncTask.completed(null);
                                })
                                .then(result -> {
                                    releaseInFlightOffer(bidEvent.getId());
                                    return result;
                                })
                                .catchException(ex -> {
                                    releaseInFlightOffer(bidEvent.getId());
                                    logger.log(
                                        Level.WARNING,
                                        b.bidEvent().getId() + " Error filtering negotiation: " + bidEvent.getId(),
                                        ex
                                    );
                                    unregisterNegotiation(neg);
                                });
                        } catch (Exception e) {
                            releaseInFlightOffer(bidEvent.getId());
                            logger.log(Level.WARNING, b.bidEvent().getId() + " Error processing event: " + event.getId(), e);
                        }
                        return null;
                    })
                    .catchException(ex -> {
                        releaseInFlightOffer(bidEvent.getId());
                        logger.log(Level.WARNING, "Error fetching nip01 for event: " + event.getId(), ex);
                    });
                return null;
            })
            .catchException(ex -> {
                releaseInFlightOffer(bidEvent.getId());
                logger.log(Level.WARNING, "Unable to decrypt negotiation event: " + event.getId(), ex);
            });
    }

    private List<SignedNostrEvent> fetchComplete(NostrFilter filter, int maximumEvents, boolean failOnLimit) throws Exception {
        return fetchComplete(List.of(filter), maximumEvents, failOnLimit);
    }

    private List<SignedNostrEvent> fetchComplete(Collection<NostrFilter> filters, int maximumEvents, boolean failOnLimit)
        throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (
            (getPool().getRelays().isEmpty() || getPool().getRelays().stream().anyMatch(relay -> !relay.isConnected())) &&
            System.nanoTime() < deadline
        ) {
            Thread.sleep(50);
        }
        Set<NostrRelay> expectedRelays = new HashSet<>(getPool().getRelays());
        if (expectedRelays.isEmpty() || expectedRelays.stream().anyMatch(relay -> !relay.isConnected())) {
            throw new IllegalStateException("Cannot perform safe recovery without all configured relays connected");
        }
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);

        List<SignedNostrEvent> events = new CopyOnWriteArrayList<>();
        Set<NostrRelay> relaysAtEose = ConcurrentHashMap.newKeySet();
        NostrSubscription subscription = getPool().subscribe(filters);
        subscription.addEventListener((sub, event, stored) -> {
            if (events.size() <= maximumEvents) events.add(event);
        });
        subscription.addEoseListener((sub, relay, stored) -> relaysAtEose.add(relay));
        subscription.open();
        try {
            while (!relaysAtEose.containsAll(expectedRelays) && System.nanoTime() < deadline) {
                Thread.sleep(25);
            }
            if (!relaysAtEose.containsAll(expectedRelays)) {
                throw new IllegalStateException("Relay recovery timed out before complete EOSE; refusing to start");
            }
            if (events.size() > maximumEvents && failOnLimit) {
                throw new IllegalStateException("Relay recovery exceeded its safe event limit");
            }
            if (events.size() > maximumEvents) return List.copyOf(events.subList(0, maximumEvents));
            return List.copyOf(events);
        } finally {
            subscription.close();
        }
    }

    protected void onNewBid(NostrSubscription sub, SignedNostrEvent event, boolean stored) {
        processBid(event)
            .catchException(ex -> {
                logger.log(Level.WARNING, "Error handling bid event: " + event.getId(), ex);
            });
    }

    private AsyncTask<Void> processBid(SignedNostrEvent event) {
        if (isClosed()) return AsyncTask.completed(null);
        AdBidEvent bid = new AdBidEvent(getTaxonomy(), event);
        try {
            if (!event.verify()) {
                logger.warning("Rejected bid event with invalid signature: " + event.getId());
                return AsyncTask.completed(null);
            }
        } catch (Exception verificationError) {
            logger.log(Level.WARNING, "Rejected bid event with invalid signature", verificationError);
            return AsyncTask.completed(null);
        }
        if (!AdBidEvent.hasWork(bid, minBidDifficulty)) return AsyncTask.completed(null);
        if (!claimBidRevision(bid)) {
            logger.fine("Ignoring superseded bid revision: " + bid.getId());
            return AsyncTask.completed(null);
        }
        if (!bid.isValid()) {
            logger.warning("Invalid bid event received: " + bid.getId());
            return AsyncTask.completed(null);
        }
        if (!trackCancellationTargets(bid)) {
            return AsyncTask.failed(new IllegalStateException("Cancellation-target tracking capacity reached"));
        }
        if (isCancelled(bid)) {
            logger.info("Ignoring cancelled bid: " + bid.getId());
            forgetAcceptedBid(bid.getId());
            untrackCancellationTargets(bid);
            return AsyncTask.completed(null);
        }

        AsyncTask<Void> processing =
            this.filterBids.apply(bid)
                .compose(accepted -> {
                    if (accepted) {
                        if (!isCurrentRevision(bid)) return AsyncTask.completed(null);
                        logger.info("New bid received: " + bid.getId());
                        return handleBid(bid);
                    } else {
                        logger.info("Bid rejected by filter: " + bid.getId());
                        forgetAcceptedBid(bid.getId());
                        untrackCancellationTargets(bid);
                        return AsyncTask.completed(null);
                    }
                });
        processing.catchException(ex -> {
            if (!negotiationListeners.containsKey(bid.getId()) && !pendingBids.containsKey(bid.getId())) {
                untrackCancellationTargets(bid);
            }
        });
        return processing;
    }

    private class Listener implements AdvListener {

        private final SecureNWCWallet wallet;
        private final Tracker tracker;

        Listener(SecureNWCWallet wallet, Tracker tracker) {
            this.wallet = wallet;
            this.tracker = tracker;
        }

        void close() {
            wallet.close();
        }

        private void settleRoutingFee(String bidId, PayResponse payment, long reserved, Long budgetWindow) {
            tracker.settleRoutingFee(bidId, "budget", reserved, payment.feesPaid(), budgetWindow);
        }

        @Override
        public synchronized void onBail(NegotiationHandler neg, AdBailEvent event, boolean initiatedByCounterparty) {
            logger.info("Bail event received: " + event);
        }

        @Override
        public synchronized void onPaymentRequest(
            NegotiationHandler neg,
            AdPaymentRequestEvent event,
            String invoice,
            NotifyPayout notifyPayout
        ) {
            logger.info("Payment request event received: " + event);

            AdBidEvent bidEvent = neg.getBidEvent();
            String bidId = bidEvent.getId();
            String budgetKey = bidEvent.getCoordinates().coords();
            BoundBid boundBid = negotiationListeners.get(bidId);
            if (
                boundBid == null ||
                boundBid.listener() != this ||
                !isActiveBid(boundBid) ||
                neg.isClosed() ||
                !neg.getDeadline().isAfter(Instant.now())
            ) {
                logger.warning("Ignoring payment request for inactive or cancelled bid: " + bidId);
                neg.bail(AdBailEvent.Reason.CANCELLED);
                return;
            }
            bidEvent
                .getDecryptedDelegatePayload(getSigner())
                .then(payload -> {
                    try {
                        if (!isActiveBid(boundBid) || neg.isClosed() || !neg.getDeadline().isAfter(Instant.now())) {
                            neg.bail(AdBailEvent.Reason.CANCELLED);
                            return null;
                        }
                        logger.finer("Decrypted delegate payload for bid: " + bidId);
                        // Reserve the actual outgoing amount atomically before contacting the wallet.
                        long dailyBudgetMsats = NGEUtils.safeLong(Objects.requireNonNull(payload.get("dailyBudget")));
                        long budgetResetInterval = 86400; // 1 day in seconds
                        Long campaignRoutingFee = bidEvent.getMaxRoutingFeeMsats();
                        long maxRoutingFeeMsats = campaignRoutingFee == null
                            ? DelegateService.this.maxRoutingFeeMsats
                            : campaignRoutingFee;
                        long payoutMsats = bidEvent.getBidMsats();
                        long feeMsats = calculateFee(payoutMsats);
                        boolean collectFee = feeCollector != null && feeMsats > 0;
                        long routingReserve = Math.multiplyExact(maxRoutingFeeMsats, collectFee ? 2L : 1L);
                        long feeOutflow = collectFee ? feeMsats : 0;
                        long totalMsats = Math.addExact(Math.addExact(payoutMsats, feeOutflow), routingReserve);
                        long maxPayouts = bidEvent.getMaxPayouts();
                        long payoutResetInterval = bidEvent.getPayoutResetInterval().getSeconds();

                        Long budgetWindow = tracker.reserve(
                            budgetKey,
                            "budget",
                            budgetResetInterval,
                            dailyBudgetMsats,
                            totalMsats
                        );
                        if (budgetWindow == null) {
                            logger.warning("Not enough daily budget left for bid: " + bidId);
                            neg.bail(AdBailEvent.Reason.OUT_OF_BUDGET);
                            return null;
                        }
                        Long payoutWindow = tracker.reserve(budgetKey, "payouts", payoutResetInterval, maxPayouts, 1);
                        if (payoutWindow == null) {
                            tracker.refund(budgetKey, "budget", totalMsats, budgetWindow);
                            logger.warning("Max payouts reached for bid: " + bidId);
                            neg.bail(AdBailEvent.Reason.PAYOUT_LIMIT);
                            return null;
                        }

                        try {
                            logger.finer("Paying invoice for " + payoutMsats + " msats");
                            AsyncTask<PayResponse> paymentTask = null;
                            boolean cancelled;
                            synchronized (DelegateService.this) {
                                cancelled =
                                    !isActiveBid(boundBid) || neg.isClosed() || !neg.getDeadline().isAfter(Instant.now());
                                if (!cancelled) {
                                    paymentTask =
                                        wallet.payInvoice(
                                            invoice,
                                            payoutMsats,
                                            maxRoutingFeeMsats,
                                            neg.getDeadline().isBefore(Instant.now().plusSeconds(60))
                                                ? neg.getDeadline()
                                                : Instant.now().plusSeconds(60),
                                            invoiceNetwork
                                        );
                                }
                            }
                            if (cancelled) {
                                // Refunds await persistence; do not pin a carrier while holding the service monitor.
                                tracker.refund(budgetKey, "budget", totalMsats, budgetWindow);
                                tracker.refund(budgetKey, "payouts", 1, payoutWindow);
                                neg.bail(AdBailEvent.Reason.CANCELLED);
                                return null;
                            }
                            PayResponse payment = paymentTask.await();
                            settleRoutingFee(budgetKey, payment, maxRoutingFeeMsats, budgetWindow);
                            logger.finer("Invoice paid");
                        } catch (Exception paymentError) {
                            if (SecureNWCWallet.isDefinitiveFailure(paymentError)) {
                                tracker.refund(budgetKey, "budget", totalMsats, budgetWindow);
                                tracker.refund(budgetKey, "payouts", 1, payoutWindow);
                            } else if (collectFee) {
                                tracker.refund(budgetKey, "budget", Math.addExact(feeMsats, maxRoutingFeeMsats), budgetWindow);
                            }
                            logger.log(
                                Level.SEVERE,
                                "Wallet returned an uncertain payout result; budget reservation is retained for safety",
                                paymentError
                            );
                            throw paymentError;
                        }

                        // Funds have left the wallet. Complete locally before notification so a
                        // transient relay failure cannot make the same negotiation payable again.
                        neg.markCompleted();
                        clickConfirmations.finish(neg.getOffer().getId(), "paid");
                        notifyPayout
                            .call("NOSTR-Ads: Payout for " + bidEvent.getAdId() + " completed!")
                            .catchException(ex -> {
                                logger.log(Level.SEVERE, "Payout completed but notification failed", ex);
                            });

                        if (collectFee) {
                            logger.info("Collecting fee of " + feeMsats + " msats");
                            AtomicBoolean feePaymentSubmitted = new AtomicBoolean(false);
                            LnUrlInvoiceRequest
                                .fetch(feeCollector)
                                .compose(request -> {
                                    LnUrlPay payService = request.service();
                                    try {
                                        return payService
                                            .fetchInvoice(feeMsats, "Delegate fee for nostr-ads", null)
                                            .then(payResp -> {
                                                InvoiceValidator.validateLnurlInvoice(
                                                    payResp.getPr(),
                                                    request.metadata(),
                                                    feeMsats,
                                                    invoiceNetwork
                                                );
                                                return payResp;
                                            });
                                    } catch (Exception e) {
                                        throw new RuntimeException("Failed to fetch fee invoice", e);
                                    }
                                })
                                .compose(payResp -> {
                                    String feeInvoice = payResp.getPr();
                                    feePaymentSubmitted.set(true);
                                    return wallet.payInvoice(
                                        feeInvoice,
                                        feeMsats,
                                        maxRoutingFeeMsats,
                                        Instant.now().plusSeconds(60),
                                        invoiceNetwork
                                    );
                                })
                                .then(payment -> {
                                    settleRoutingFee(budgetKey, payment, maxRoutingFeeMsats, budgetWindow);
                                    return payment;
                                })
                                .catchException(ex -> {
                                    if (!feePaymentSubmitted.get() || SecureNWCWallet.isDefinitiveFailure(ex)) {
                                        tracker.refund(
                                            budgetKey,
                                            "budget",
                                            Math.addExact(feeMsats, maxRoutingFeeMsats),
                                            budgetWindow
                                        );
                                    }
                                    logger.log(Level.SEVERE, "Failed to pay fee for negotiation: " + bidEvent.getId(), ex);
                                });
                        }
                    } catch (Exception e) {
                        logger.log(Level.WARNING, "Failed to process payment request: " + e.getMessage(), e);
                        neg.bail(AdBailEvent.Reason.FAILED_PAYMENT);
                    }
                    return null;
                })
                .catchException(ex -> {
                    logger.log(Level.WARNING, "Failed to decrypt delegate payload for bid: " + bidEvent.getId(), ex);
                    neg.bail(AdBailEvent.Reason.FAILED_PAYMENT);
                });
        }

        @Override
        public void onClose(NegotiationHandler neg, AdOfferEvent offer) {
            if (!isClosed() && offer != null) clickConfirmations.finish(offer.getId(), neg.isCompleted() ? "paid" : "closed");
        }
    }

    private static final class PendingBid {

        final AdBidEvent bid;
        final Map<String, SignedNostrEvent> offers = new LinkedHashMap<>();

        PendingBid(AdBidEvent bid) {
            this.bid = bid;
        }

        void defer(SignedNostrEvent event) {
            if (offers.size() >= MAX_IN_FLIGHT_OFFERS_PER_BID) return;
            List<NostrPublicKey> targets = bid.getTargetedOfferers();
            if (targets == null || targets.contains(event.getPubkey())) offers.putIfAbsent(event.getId(), event);
        }
    }

    private synchronized void reserveBid(AdBidEvent bidEvent) {
        if (isClosed()) throw new IllegalStateException("Delegate service is closed");
        cleanupExpiredBids();
        if (!hasTrackingCapacity(bidEvent)) {
            throw new IllegalStateException("Delegate bid tracking capacity reached");
        }
        if (
            negotiationListeners.containsKey(bidEvent.getId()) ||
            pendingBids.putIfAbsent(bidEvent.getId(), new PendingBid(bidEvent)) != null
        ) {
            throw new IllegalStateException("Bid already being handled: " + bidEvent.getId());
        }
    }

    public AsyncTask<Void> handleBid(AdBidEvent bidEvent) {
        reserveBid(bidEvent);
        logger.info("Handling bid: " + bidEvent.getId());
        AsyncTask<Void> handling = bidEvent
            .getDecryptedDelegatePayload(getSigner())
            .compose(payload -> {
                SecureNWCWallet wallet;
                if (isClosed()) throw new IllegalStateException("Delegate service is closed");
                if (bidEvent.requiresClickConfirmation()) {
                    if (!clickConfirmationEnabled) throw new IllegalArgumentException("Click confirmation is not supported");
                    String secret = NGEUtils.safeString(payload.get("confirmationSecret"));
                    if (!secret.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Missing confirmation secret");
                } else if (payload.containsKey("confirmationSecret")) {
                    throw new IllegalArgumentException("Confirmation secret requires public click confirmation setting");
                }
                String nwc = NGEUtils.safeString(Objects.requireNonNull(payload.get("nwc")));
                try {
                    NWCUri walletUri = new NWCUri(nwc);
                    walletUri.getSigner();
                    wallet = new SecureNWCWallet(walletUri);
                } catch (Exception invalidUri) {
                    throw new IllegalArgumentException("Invalid NWC connection");
                }
                BoundBid bound = new BoundBid(bidEvent, new Listener(wallet, tracker));
                try {
                    return recordBid(bound).catchException(error -> bound.close());
                } catch (Exception error) {
                    bound.close();
                    throw error;
                }
            });
        handling.catchException(error -> pendingBids.remove(bidEvent.getId()));
        return handling;
    }

    private void checkPendingBid(AdBidEvent bid) {
        if (isClosed()) throw new IllegalStateException("Delegate service is closed");
        if (isCancelled(bid) || bid.isExpired()) {
            forgetAcceptedBid(bid.getId());
            throw new IllegalStateException("Bid was cancelled or expired while being initialized");
        }
        if (!isCurrentRevision(bid)) throw new IllegalStateException("Bid was superseded while being initialized");
    }

    private synchronized AsyncTask<Void> recordBid(BoundBid bound) {
        AdBidEvent bid = bound.bidEvent();
        cleanupExpiredBids();
        checkPendingBid(bid);
        // Keep the reservation until the snapshot is durable. A newer revision or a
        // cancellation can arrive while VStore is writing it.
        return rememberAcceptedBid(bid)
            .then(ignored -> {
                PendingBid pending;
                synchronized (DelegateService.this) {
                    checkPendingBid(bid);
                    pending = pendingBids.remove(bid.getId());
                    if (pending == null) throw new IllegalStateException("Campaign reservation was withdrawn");
                    negotiationListeners.put(bid.getId(), bound);
                }
                // An early offer must pass all the same checks as a live one.
                for (SignedNostrEvent event : pending.offers.values()) {
                    try {
                        processOffer(bound, event);
                    } catch (Exception error) {
                        logger.log(Level.WARNING, "Unable to process deferred offer: " + event.getId(), error);
                    }
                }
                return null;
            });
    }

    @Override
    protected void onAdCancelledById(@Nonnull String id, @Nonnull NostrPublicKey cancellationAuthor) {
        super.onAdCancelledById(id, cancellationAuthor);
        BoundBid bid = negotiationListeners.get(id);
        if (bid != null && bid.bidEvent().getPubkey().equals(cancellationAuthor) && isCancelled(bid.bidEvent())) {
            negotiationListeners.remove(id);
            seenOffersByBid.remove(id);
            forgetAcceptedBid(id);
            bid.close();
            untrackCancellationTargets(bid.bidEvent());
        }
    }

    @Override
    protected void onAdCancelledByCoordinates(@Nonnull String addr, @Nonnull NostrPublicKey cancellationAuthor) {
        super.onAdCancelledByCoordinates(addr, cancellationAuthor);
        negotiationListeners
            .entrySet()
            .removeIf(b -> {
                AdBidEvent bidEvent = b.getValue().bidEvent();
                if (
                    bidEvent.getPubkey().equals(cancellationAuthor) &&
                    bidEvent.getCoordinates() != null &&
                    bidEvent.getCoordinates().coords().equals(addr) &&
                    isCancelled(bidEvent)
                ) {
                    logger.info("Bid event cancelled by coordinates: " + addr);
                    b.getValue().close();
                    seenOffersByBid.remove(bidEvent.getId());
                    forgetAcceptedBid(bidEvent.getId());
                    untrackCancellationTargets(bidEvent);
                    return true;
                }
                return false;
            });
    }

    private long calculateFee(long payoutMsats) {
        if (feeCollector == null) return 0;
        return Math.min(maxFeeMsats, Math.max(minFeeMsats, (long) (payoutMsats * percentFee)));
    }

    private synchronized void cleanupExpiredBids() {
        negotiationListeners
            .entrySet()
            .removeIf(entry -> {
                if (entry.getValue().bidEvent().isExpired()) {
                    entry.getValue().close();
                    seenOffersByBid.remove(entry.getKey());
                    forgetAcceptedBid(entry.getKey());
                    untrackCancellationTargets(entry.getValue().bidEvent());
                    return true;
                }
                return false;
            });
    }

    private boolean hasTrackingCapacity(AdBidEvent candidate) {
        if (maxTrackedBidsPerAdvertiser == 0) return true;
        long advertiserBids = negotiationListeners
            .values()
            .stream()
            .filter(bound -> bound.bidEvent().getPubkey().equals(candidate.getPubkey()))
            .count();
        long pendingForAdvertiser = pendingBids
            .values()
            .stream()
            .filter(pending -> pending.bid.getPubkey().equals(candidate.getPubkey()))
            .count();
        return advertiserBids + pendingForAdvertiser < maxTrackedBidsPerAdvertiser;
    }

    private synchronized boolean reserveInFlightOffer(String bidId) {
        int inFlight = inFlightOffersByBid.getOrDefault(bidId, 0);
        if (inFlight >= MAX_IN_FLIGHT_OFFERS_PER_BID) return false;
        inFlightOffersByBid.put(bidId, inFlight + 1);
        return true;
    }

    private synchronized boolean isActiveBid(BoundBid expected) {
        AdBidEvent bid = expected.bidEvent();
        return (
            !isClosed() && negotiationListeners.get(bid.getId()) == expected && isCurrentRevision(bid) && !isCancelled(bid)
        );
    }

    private synchronized void releaseInFlightOffer(String bidId) {
        int inFlight = inFlightOffersByBid.getOrDefault(bidId, 0);
        if (inFlight <= 1) inFlightOffersByBid.remove(bidId); else inFlightOffersByBid.put(bidId, inFlight - 1);
    }

    private boolean rememberValidOffer(String bidId, String offerId) {
        Set<String> offers = seenOffersByBid.computeIfAbsent(bidId, ignored -> new LinkedHashSet<>());
        synchronized (offers) {
            if (!offers.add(offerId)) return false;
            if (offers.size() > MAX_SEEN_OFFERS_PER_BID) {
                var iterator = offers.iterator();
                iterator.next();
                iterator.remove();
            }
            return true;
        }
    }

    private AsyncTask<Void> rememberAcceptedBid(SignedNostrEvent bid) {
        String coordinates = bidCoordinate(bid);
        persistedBids
            .entrySet()
            .removeIf(entry -> !entry.getKey().equals(bid.getId()) && bidCoordinate(entry.getValue()).equals(coordinates));
        persistedBids.put(bid.getId(), bid);
        return persistAcceptedBids();
    }

    private String bidCoordinate(SignedNostrEvent bid) {
        return bid.getCoordinates() == null ? bid.getPubkey().asHex() + ":" + bid.getId() : bid.getCoordinates().coords();
    }

    private synchronized void rememberCurrentRevision(SignedNostrEvent candidate) {
        String coordinates = bidCoordinate(candidate);
        SignedNostrEvent current = currentBidRevisions.get(coordinates);
        if (current == null || compareBidRevisions(candidate, current) > 0) {
            currentBidRevisions.put(coordinates, candidate);
        }
    }

    private synchronized boolean claimBidRevision(SignedNostrEvent candidate) {
        String coordinates = bidCoordinate(candidate);
        SignedNostrEvent current = currentBidRevisions.get(coordinates);
        if (current != null) {
            if (current.getId().equals(candidate.getId())) return true;
            if (compareBidRevisions(candidate, current) <= 0) return false;
        }

        currentBidRevisions.put(coordinates, candidate);
        if (current == null) return true;

        BoundBid previous = negotiationListeners.remove(current.getId());
        pendingBids.remove(current.getId());
        seenOffersByBid.remove(current.getId());
        if (previous != null) {
            previous.close();
            untrackCancellationTargets(previous.bidEvent());
        }

        // If the previous authoritative revision was durable, persist the newer signed
        // revision even when later application validation rejects it. Otherwise a restart
        // could incorrectly resurrect the older replaceable event.
        if (persistedBids.remove(current.getId()) != null) {
            persistedBids.put(candidate.getId(), candidate);
            persistAcceptedBids();
        }
        return true;
    }

    private synchronized boolean isCurrentRevision(SignedNostrEvent candidate) {
        SignedNostrEvent current = currentBidRevisions.get(bidCoordinate(candidate));
        return current != null && current.getId().equals(candidate.getId());
    }

    private int compareBidRevisions(SignedNostrEvent left, SignedNostrEvent right) {
        int byTimestamp = left.getCreatedAt().compareTo(right.getCreatedAt());
        return byTimestamp != 0 ? byTimestamp : right.getId().compareTo(left.getId());
    }

    private synchronized void forgetAcceptedBid(String bidId) {
        if (persistedBids.remove(bidId) != null) persistAcceptedBids();
    }

    // Submit snapshots in revision order under the service monitor. Waiting here
    // can pin every Java 21 carrier thread before the storage queue can run.
    private AsyncTask<Void> persistAcceptedBids() {
        if (bidStateStore == null) return AsyncTask.completed(null);
        AsyncTask<Void> write;
        try {
            Map<String, Object> saved = new LinkedHashMap<>();
            persistedBids.forEach((id, event) -> saved.put(id, event.toMap()));
            write =
                bidStateStore.writeFully(
                    "nostrads/accepted-bids",
                    NGEPlatform.get().toJSON(saved).getBytes(StandardCharsets.UTF_8)
                );
        } catch (Exception error) {
            write = AsyncTask.failed(error);
        }
        return write.catchException(error -> {
            logger.log(Level.SEVERE, "Unable to persist campaign state; stopping delegate", error);
            close();
        });
    }
}
