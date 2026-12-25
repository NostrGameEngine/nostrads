/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.delegate;

import java.math.*;
import java.time.*;
import java.util.*;
import java.util.function.*;
import org.ngengine.lnurl.LnAddress;
import org.ngengine.nostr4j.event.*;
import org.ngengine.nostr4j.keypair.NostrPublicKey;
import org.ngengine.nostr4j.signer.NostrSigner;
import org.ngengine.nostrads.client.services.delegate.*;
import org.ngengine.nostrads.client.services.delegate.SettlementRepository.Decision;
import org.ngengine.nostrads.delegate.storage.sqlite.*;
import org.ngengine.nostrads.protocol.*;
import org.ngengine.nostrads.protocol.negotiation.*;
import org.ngengine.nostrads.protocol.types.*;
import org.ngengine.platform.AsyncTask;
import org.ngengine.wallets.nip47.NWCUri;

/** Stateless NIP-AD processing. An accepted offer does not retain a handler, timer, pool or wallet. */
public final class Negotiations implements ClickReceiver {

    public interface Destinations {
        String resolve(String app) throws Exception;
    }

    private final Map<String, Object> config;
    private final NostrSigner signer;
    private final Bids bids;
    private final Ledger ledger;
    private final Outbox out;
    private final String owner, collector;
    private final long min, max, routing;
    private final BigDecimal rate;
    private final Destinations profiles;
    private final AdTaxonomy taxonomy = new AdTaxonomy();
    private final Function<AdBidEvent, AsyncTask<Boolean>> moderation;
    private final LookupCache<AdBidEvent> revisions = new LookupCache<>(2048, 900);
    private final LookupCache<Boolean> labels = new LookupCache<>(10000, 30);

    public Negotiations(
        Map<String, Object> config,
        NostrSigner signer,
        Bids bids,
        Ledger ledger,
        Outbox out,
        Destinations profiles,
        Function<AdBidEvent, AsyncTask<Boolean>> moderation
    ) throws Exception {
        this.config = config;
        this.signer = signer;
        this.bids = bids;
        this.out = out;
        this.ledger = ledger;
        this.profiles = profiles;
        this.moderation = moderation;
        owner = signer.getPublicKey().await().asHex();
        collector = config.get("feeCollectorLnAddress") instanceof String address ? new LnAddress(address).toBech32() : null;
        min = Settings.amount(config.getOrDefault("minFeeMsats", 0));
        max = Settings.amount(config.getOrDefault("maxFeeMsats", 10000));
        routing = Settings.amount(config.getOrDefault("maxRoutingFeeMsats", 10000));
        rate = new BigDecimal(config.getOrDefault("percentFee", 0.01).toString());
        if (routing < 0) throw new IllegalArgumentException("Invalid routing reserve");
        AdProfileMetadata.fees(min, rate.doubleValue(), max);
    }

    private boolean allowed(String type, String key) {
        return (
            !(config.get(type + "Blacklist") instanceof List<?> denied && denied.contains(key)) &&
            (!(config.get(type + "Whitelist") instanceof List<?> allowed) || allowed.contains(key))
        );
    }

    public void invalidate(SignedNostrEvent label) {
        for (List<String> row : label.getTagRows()) if (row.size() > 1 && row.getFirst().equals("e")) labels.invalidate(
            row.get(1)
        );
    }

    private boolean approved(AdBidEvent event) throws Exception {
        return labels.get(event.getId(), () -> Network.waitFor(moderation.apply(event), 8));
    }

    public Map<String, Object> payload(AdBidEvent bid) throws Exception {
        return Network.waitFor(bid.getDecryptedDelegatePayload(signer), 5);
    }

    public Ledger.Terms terms(AdBidEvent bid) throws Exception {
        Map<String, Object> data = payload(bid);
        if (bid.requiresClickConfirmation()) {
            if (
                config.get("confirmationUrl") == null ||
                !(data.get("confirmationSecret") instanceof String secret) ||
                !secret.matches("[0-9a-f]{64}")
            ) throw new IllegalArgumentException("Confirmation unavailable");
        } else if (data.containsKey("confirmationSecret")) throw new IllegalArgumentException("Unexpected confirmation secret");
        new NWCUri((String) data.get("nwc")).getSigner();
        long amount = bid.getBidMsats();
        long fee = collector == null ? 0 : Math.clamp(rate.multiply(BigDecimal.valueOf(amount)).longValue(), min, max);
        return new Ledger.Terms(
            amount,
            fee,
            bid.getMaxRoutingFeeMsats() == null ? routing : bid.getMaxRoutingFeeMsats(),
            Settings.amount(data.get("dailyBudget")),
            bid.getMaxPayouts(),
            bid.getPayoutResetInterval().getSeconds(),
            collector
        );
    }

    public void revision(SignedNostrEvent event) throws Exception {
        if (event.getKind() != 30100 || !event.verify() || event.getCreatedAt().isAfter(Instant.now().plusSeconds(60))) return;
        if (
            !owner.equals(event.getFirstTagFirstValue("D")) &&
            !bids.tracked(event.getPubkey().asHex(), event.getFirstTagFirstValue("d"))
        ) return;
        boolean candidate = owner.equals(event.getFirstTagFirstValue("D")) && allowed("bidders", event.getPubkey().asHex());
        bids.admit(
            event,
            candidate,
            () -> {
                AdBidEvent bid = new AdBidEvent(taxonomy, event);
                if (!bid.isValid()) return false;
                Ledger.Terms terms;
                try {
                    terms = terms(bid);
                } catch (Exception invalid) {
                    return false;
                }
                return terms.total() <= terms.budget() && approved(bid);
            }
        );
    }

    public AdBidEvent bid(String id, boolean active) throws Exception {
        // A cached public revision is never evidence of admission or a spending authorization.
        if (active && !bids.active(id)) {
            revisions.invalidate(id);
            return null;
        }
        return revisions.get(
            id,
            () -> {
                String raw = bids.event(id, false);
                if (raw == null || raw.isEmpty()) throw new IllegalStateException("Missing stored bid");
                AdBidEvent bid = new AdBidEvent(taxonomy, SignedNostrEvent.fromJSON(raw));
                if (
                    !id.equals(bid.getId()) || !owner.equals(bid.getDelegate().asHex()) || !bid.verify()
                ) throw new IllegalStateException("Invalid stored bid");
                return bid;
            }
        );
    }

    public String statistics() {
        return "revisionsHitMissJoinedEvicted=" + revisions + " labelsHitMissJoinedEvicted=" + labels;
    }

    public static Ledger.Reply reply(SignedNostrEvent event) {
        return new Ledger.Reply(event.getId(), event.toEventJSON());
    }

    public AdOfferEvent original(Ledger.Offer row) throws Exception {
        return new AdOfferEvent(signer, SignedNostrEvent.fromJSON(row.event()), Map.of("type", "offer"));
    }

    private Ledger.Reply bail(AdOfferEvent offer, AdBailEvent.Reason reason, long until) throws Exception {
        return reply(
            new AdBailEvent.AdBailBuilder()
                .withReason(reason)
                .withExpiration(Instant.ofEpochSecond(until))
                .build(signer, offer)
                .await()
        );
    }

    private void reject(AdOfferEvent offer, AdBailEvent.Reason reason) throws Exception {
        long until = Instant.now().getEpochSecond() + 60;
        out.reply(bail(offer, reason, until), offer.getId(), until);
    }

    public Ledger.Reply outcome(Ledger.Leg leg, boolean success) throws Exception {
        if (!leg.name().equals("publisher")) return null;
        AdOfferEvent offer = original(ledger.find(leg.offer()));
        if (!success) return bail(offer, AdBailEvent.Reason.FAILED_PAYMENT, leg.expires());
        return reply(
            new AdPayoutEvent.PayoutBuilder()
                .withMessage("Paid")
                .withExpiration(Instant.ofEpochSecond(leg.expires()))
                .build(signer, offer)
                .await()
        );
    }

    private static boolean target(List<NostrPublicKey> targets, NostrPublicKey key) {
        return targets == null || targets.contains(key);
    }

    private static boolean single(SignedNostrEvent e, String name) {
        return e.getTag(name) != null && e.getTag(name).size() == 1;
    }

    public boolean addressed(SignedNostrEvent event) {
        return (
            event.getKind() == 30101 &&
            single(event, "p") &&
            owner.equals(event.getFirstTagFirstValue("p")) &&
            single(event, "d") &&
            event.getExpiration() != null &&
            event.getExpiration().isAfter(Instant.now())
        );
    }

    public void offer(SignedNostrEvent event, boolean overloaded) throws Exception {
        if (!addressed(event) || !single(event, "y")) return;
        AdOfferEvent offer = AdNegotiationEvent.<AdOfferEvent>cast(signer, event, null).await();
        offer.checkValid();
        if (ledger.find(offer.getId()) != null) return;
        if (overloaded) {
            reject(offer, AdBailEvent.Reason.UNKNOWN);
            return;
        }
        AdBidEvent bid = bid(offer.getTargetEvent(), true);
        String viewer = event.getPubkey().asHex();
        if (
            bid == null ||
            !allowed("offerers", viewer) ||
            !allowed("bidders", bid.getPubkey().asHex()) ||
            !target(bid.getTargetedOfferers(), offer.getPubkey()) ||
            !target(bid.getTargetedApps(), offer.getAppPubkey()) ||
            !approved(bid) ||
            (bid.requiresClickConfirmation() && ledger.coolingDown(bid.getId()))
        ) {
            reject(offer, AdBailEvent.Reason.CANCELLED);
            return;
        }
        Ledger.Terms terms = terms(bid);
        Decision decision = ledger.available(bid.getId(), terms);
        if (decision != Decision.WAITING) {
            reject(offer, AdBailEvent.Reason.valueOf(decision.name()));
            return;
        }
        String app = offer.getAppPubkey().asHex();
        String destination = profiles.resolve(app);
        long deadline = Math.min(Instant.now().plus(bid.getHoldTime()).getEpochSecond(), bid.getExpiration().getEpochSecond());
        if (!event.getExpiration().isAfter(Instant.now())) return;
        int penalty = bid.requiresClickConfirmation() ? ledger.paymentDifficulty(bid.getId(), viewer) : 0;
        AdAcceptOfferEvent.AdAcceptOfferBuilder builder = new AdAcceptOfferEvent.AdAcceptOfferBuilder();
        builder.requestDifficulty(penalty);
        builder.withExpiration(Instant.ofEpochSecond(deadline));
        Ledger.Offer row = new Ledger.Offer(
            event.getId(),
            bid.getId(),
            viewer,
            app,
            deadline,
            event.toEventJSON(),
            destination,
            bid.requiresClickConfirmation(),
            penalty
        );
        if (!ledger.accept(row, reply(builder.build(signer, offer).await()), terms) && ledger.find(row.id()) == null) reject(
            offer,
            AdBailEvent.Reason.UNKNOWN
        );
    }

    public void signal(SignedNostrEvent event) throws Exception {
        if (!addressed(event)) return;
        Ledger.Offer row = ledger.find(event.getFirstTagFirstValue("d"));
        if (
            row == null || !row.viewer().equals(event.getPubkey().asHex()) || row.expires() <= Instant.now().getEpochSecond()
        ) return;
        AdOfferEvent offer = original(row);
        AdNegotiationEvent parsed = AdNegotiationEvent.cast(signer, event, offer).await();
        parsed.checkValid();
        if (parsed instanceof AdBailEvent) ledger.bail(row.id(), row.viewer());
        if (parsed instanceof AdPaymentRequestEvent && (row.penalty() == 0 || AdBidEvent.hasWork(event, row.penalty()))) {
            AdBidEvent active = bid(row.bid(), true);
            if (active == null) return;
            Decision result = ledger.click(
                row.id(),
                row.viewer(),
                event.toEventJSON(),
                active.getConversionWindow().getSeconds()
            );
            if (result == Decision.OUT_OF_BUDGET || result == Decision.PAYOUT_LIMIT) reject(
                offer,
                AdBailEvent.Reason.valueOf(result.name())
            );
        }
    }

    public String confirmationRevision(String author, String creative, String offerId) throws Exception {
        Ledger.Offer row = ledger.find(offerId);
        if (row == null) throw new IllegalArgumentException("Unknown offer");
        AdBidEvent bid = bid(row.bid(), true);
        if (bid == null || !author.equals(bid.getPubkey().asHex()) || !creative.equals(bid.getAdId())) {
            throw new IllegalArgumentException("Unknown creative");
        }
        return bid.getId();
    }

    public AsyncTask<String> getClickConfirmationSecret(String bidId, String offerId) {
        try {
            Ledger.Offer o = ledger.find(offerId);
            if (
                o == null || !o.bid().equals(bidId) || !o.confirmation() || o.expires() <= Instant.now().getEpochSecond()
            ) throw new IllegalArgumentException("Unknown offer");
            return AsyncTask.completed((String) payload(bid(bidId, true)).get("confirmationSecret"));
        } catch (Exception error) {
            return AsyncTask.failed(error);
        }
    }

    public void confirmClick(String bidId, String offerId) throws Exception {
        Decision result = ledger.confirm(offerId, bidId);
        if (result == Decision.EXPIRED) throw new IllegalArgumentException("Expired offer");
        if (result == Decision.OUT_OF_BUDGET || result == Decision.PAYOUT_LIMIT) reject(
            original(ledger.find(offerId)),
            AdBailEvent.Reason.valueOf(result.name())
        );
    }
}
