/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.delegate;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.ngengine.bolt11.*;
import org.ngengine.lnurl.LnUrl;
import org.ngengine.nostr4j.event.SignedNostrEvent;
import org.ngengine.nostr4j.proto.NostrMessageAck;
import org.ngengine.nostrads.client.negotiation.*;
import org.ngengine.nostrads.client.services.delegate.SecureNWCWallet;
import org.ngengine.nostrads.delegate.storage.sqlite.Ledger;
import org.ngengine.nostrads.security.VerifiedNostrPool;
import org.ngengine.platform.AsyncTask;
import org.ngengine.wallets.*;
import org.ngengine.wallets.nip47.NWCUri;

/** A single-use wallet pool provides a commit barrier on the actual signed NIP-47 request. */
public final class Payments {

    private final Negotiations protocol;
    private final Ledger ledger;
    private final Bolt11NetworkType network;
    private final LookupCache<LnUrlInvoiceRequest> parameters = new LookupCache<>(2048, 300);
    private final LookupCache<SignedNostrEvent> capabilities = new LookupCache<>(2048, 300);

    public void invalidate(String destination) {
        parameters.invalidate(destination);
    }

    public String statistics() {
        return "lnurlHitMissJoinedEvicted=" + parameters + " walletHitMissJoinedEvicted=" + capabilities;
    }

    private final Semaphore[] channels = new Semaphore[256];
    public final LongAdder submitted = new LongAdder(), lookups = new LongAdder(), overruns = new LongAdder();

    public Payments(Negotiations protocol, Ledger ledger, Bolt11NetworkType network) {
        this.protocol = protocol;
        this.ledger = ledger;
        this.network = network;
        Arrays.setAll(channels, i -> new Semaphore(1));
    }

    private final class CommitPool extends VerifiedNostrPool {

        private final Ledger.Leg leg;
        private String hash;
        private String connection;

        // Only signed public wallet information is reusable. Every payment still
        // has its own reply subscription, invoice and durable commit barrier.
        @Override
        public AsyncTask<List<SignedNostrEvent>> fetch(org.ngengine.nostr4j.NostrFilter filter, int limit, Duration timeout) {
            if (
                connection == null || filter.getKinds() == null || !filter.getKinds().equals(List.of(SecureNWCWallet.INFO_KIND))
            ) return super.fetch(filter, limit, timeout);
            return org.ngengine.platform.NGEPlatform
                .get()
                .wrapPromise((resolve, reject) -> {
                    Thread.startVirtualThread(() -> {
                        try {
                            SignedNostrEvent info = capabilities.get(
                                connection,
                                () -> {
                                    List<SignedNostrEvent> events = Network.waitFor(super.fetch(filter, limit, timeout), 31);
                                    if (events.isEmpty()) return null;
                                    SignedNostrEvent event = events.getFirst();
                                    if (!filter.matches(event) || !event.verify()) throw new IllegalArgumentException(
                                        "Invalid wallet information"
                                    );
                                    return event;
                                }
                            );
                            resolve.accept(info == null ? List.of() : List.of(info));
                        } catch (Exception e) {
                            reject.accept(e);
                        }
                    });
                });
        }

        private boolean sent, closed;

        CommitPool(Ledger.Leg leg) {
            this.leg = leg;
        }

        @Override
        public synchronized AsyncTask<List<AsyncTask<NostrMessageAck>>> publish(SignedNostrEvent event) {
            try {
                if (
                    closed ||
                    sent ||
                    event.getKind() != SecureNWCWallet.REQUEST_KIND ||
                    hash == null ||
                    !ledger.begin(leg, hash, event.getId())
                ) throw new IllegalStateException("Reservation unavailable");
                sent = true;
                submitted.increment();
                return super.publish(event);
            } catch (Exception error) {
                return AsyncTask.failed(error);
            }
        }

        synchronized boolean stopSending() {
            closed = true;
            return sent;
        }
    }

    private static String hash(String invoice, Bolt11NetworkType network) throws Exception {
        return HexFormat
            .of()
            .formatHex(
                Bolt11
                    .decode(invoice, network)
                    .getTags()
                    .stream()
                    .filter(tag -> tag.tagName() == Bolt11TagName.PAYMENT_HASH)
                    .findFirst()
                    .orElseThrow()
                    .getValueAsBytes()
            );
    }

    private String invoice(Ledger.Leg leg) throws Exception {
        String dest = leg.destination();
        try {
            LnUrlInvoiceRequest request = parameters.get(
                dest,
                () -> Network.waitFor(LnUrlInvoiceRequest.fetch(new LnUrl(dest)), 10)
            );
            String invoice = Network.waitFor(request.service().fetchInvoice(leg.amount(), "Nostr Ads", null), 10).getPr();
            InvoiceValidator.validateLnurlInvoice(invoice, request.metadata(), leg.amount(), network);
            return invoice;
        } catch (Exception error) {
            parameters.invalidate(dest);
            throw error;
        }
    }

    private void reconcile(Ledger.Leg leg, SecureNWCWallet wallet) throws Exception {
        if (!Network.waitFor(wallet.getSupportedMethods(), 10).contains("lookup_invoice")) return;
        lookups.increment();
        InvoiceData data = Network.waitFor(wallet.lookupInvoice(leg.hash(), null, Instant.now().plusSeconds(30)), 35);
        if (
            data == null ||
            data.type() != InvoiceType.outgoing ||
            data.settledAt() == null ||
            data.amountMsats() != leg.amount() ||
            !leg.hash().equals(data.paymentHash()) ||
            !leg.hash().equals(hash(data.invoice(), network))
        ) return;
        InvoiceValidator.validatePaymentPreimage(data.invoice(), data.preimage(), network);
        // This API exposes a primitive long. Ambiguous zero does not authorize releasing the allowance.
        Long fee = data.feesPaid() > 0 ? Long.valueOf(data.feesPaid()) : null;
        ledger.finish(leg, Ledger.Outcome.SUCCEEDED, fee, protocol.outcome(leg, true));
    }

    public void process(Ledger.Leg leg, boolean lookup) throws Exception {
        CommitPool pool = new CommitPool(leg);
        SecureNWCWallet wallet = null;
        Semaphore channel = null;
        Ledger.Outcome result = Ledger.Outcome.UNKNOWN;
        Long fees = null;
        try {
            if (lookup) ledger.defer(leg, 300);
            NWCUri uri = new NWCUri((String) protocol.payload(protocol.bid(leg.bid(), false)).get("nwc"));
            Semaphore available = channels[uri.getSigner().getPublicKey().await().hashCode() & 255];
            if (!available.tryAcquire()) {
                ledger.defer(leg, 1);
                return;
            }
            channel = available;
            SecureNWCWallet.validateRelays(uri);
            pool.connection =
                HexFormat
                    .of()
                    .formatHex(
                        java.security.MessageDigest
                            .getInstance("SHA-256")
                            .digest(
                                (
                                    uri.getPubkey().asHex() + uri.getSigner().getPublicKey().await().asHex() + uri.getRelays()
                                ).getBytes(java.nio.charset.StandardCharsets.UTF_8)
                            )
                    );
            if (lookup) {
                wallet = new SecureNWCWallet(new VerifiedNostrPool(), uri);
                reconcile(leg, wallet);
                return;
            }
            Instant deadline = Instant.ofEpochSecond(leg.expires());
            if (!deadline.isAfter(Instant.now()) || protocol.bid(leg.bid(), true) == null) throw new IllegalStateException(
                "Expired"
            );
            String invoice = invoice(leg);
            pool.hash = hash(invoice, network);
            wallet = new SecureNWCWallet(pool, uri);
            Instant limit = Instant.now().plusSeconds(60);
            PayResponse response = Network.waitFor(
                wallet.payInvoice(invoice, leg.amount(), leg.routing(), deadline.isBefore(limit) ? deadline : limit, network),
                65
            );
            fees = response.feesPaid();
            if (fees != null && fees > leg.routing()) overruns.increment();
            result = Ledger.Outcome.SUCCEEDED;
        } catch (Exception error) {
            if (pool.connection != null) capabilities.invalidate(pool.connection);
            if (lookup) return;
            if (!pool.stopSending() || SecureNWCWallet.isDefinitiveFailure(error)) result = Ledger.Outcome.FAILED;
        } finally {
            pool.stopSending();
            if (channel != null) channel.release();
            if (wallet != null) wallet.close();
            if (wallet == null || lookup) pool.close();
        }
        ledger.finish(
            leg,
            result,
            fees,
            result == Ledger.Outcome.UNKNOWN ? null : protocol.outcome(leg, result == Ledger.Outcome.SUCCEEDED)
        );
    }
}
