/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.client.services.delegate;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import java.net.InetAddress;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.ngengine.bolt11.Bolt11NetworkType;
import org.ngengine.nostr4j.NostrPool;
import org.ngengine.nostrads.client.negotiation.InvoiceValidator;
import org.ngengine.nostrads.security.VerifiedNostrPool;
import org.ngengine.platform.AsyncTask;
import org.ngengine.platform.NGEPlatform;
import org.ngengine.wallets.PayResponse;
import org.ngengine.wallets.nip47.NWCException;
import org.ngengine.wallets.nip47.NWCUri;
import org.ngengine.wallets.nip47.NWCWallet;

/**
 * NIP-47 wallet path that authenticates replies and validates payment results.
 */
public final class SecureNWCWallet extends NWCWallet {

    private final NostrPool ownedPool;

    public SecureNWCWallet(NWCUri uri) {
        this(validatedPool(uri), uri);
    }

    public SecureNWCWallet(NostrPool pool, NWCUri uri) {
        super(pool, uri);
        this.ownedPool = pool;
    }

    private static NostrPool validatedPool(NWCUri uri) {
        validateRelays(uri);
        return new VerifiedNostrPool();
    }

    public static void validateRelays(NWCUri uri) {
        List<String> relays = uri.getRelays();
        if (relays.isEmpty() || relays.size() > 5) {
            throw new IllegalArgumentException("NWC must specify between one and five relays");
        }
        for (String relay : relays) validatePublicRelay(relay);
    }

    private static void validatePublicRelay(String relay) {
        try {
            URI uri = URI.create(relay);
            if (!"wss".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null) {
                throw new IllegalArgumentException("NWC relays must be public wss URLs without credentials");
            }
            String host = uri.getHost();
            if ("localhost".equalsIgnoreCase(host) || host.endsWith(".localhost") || host.endsWith(".local")) {
                throw new IllegalArgumentException("Local NWC relay host is not allowed");
            }
            for (InetAddress address : InetAddress.getAllByName(host)) {
                byte[] raw = address.getAddress();
                boolean uniqueLocalV6 = raw.length == 16 && (raw[0] & 0xfe) == 0xfc;
                if (
                    address.isAnyLocalAddress() ||
                    address.isLoopbackAddress() ||
                    address.isLinkLocalAddress() ||
                    address.isSiteLocalAddress() ||
                    address.isMulticastAddress() ||
                    uniqueLocalV6
                ) {
                    throw new IllegalArgumentException("NWC relay resolves to a non-public address");
                }
            }
        } catch (IllegalArgumentException securityError) {
            throw securityError;
        } catch (Exception error) {
            throw new IllegalArgumentException("Invalid or unresolvable NWC relay", error);
        }
    }

    /**
     * Only explicit rejections authorize releasing the payment reservation.
     * Generic errors and timeouts can arrive after the wallet has submitted a payment.
     */
    public static boolean isDefinitiveFailure(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof NWCException) {
                return List
                    .of(
                        "RATE_LIMITED",
                        "NOT_IMPLEMENTED",
                        "INSUFFICIENT_BALANCE",
                        "QUOTA_EXCEEDED",
                        "RESTRICTED",
                        "UNAUTHORIZED",
                        "UNSUPPORTED_ENCRYPTION"
                    )
                    .contains(((NWCException) current).getCode());
            }
            current = current.getCause();
        }
        return false;
    }

    @Override
    public void close() {
        super.close();
        ownedPool.close();
    }

    public AsyncTask<PayResponse> payInvoice(
        @Nonnull String invoice,
        long amountMsats,
        long maxRoutingFeeMsats,
        @Nullable Instant expiresAt,
        @Nonnull Bolt11NetworkType invoiceNetwork
    ) {
        if (amountMsats <= 0 || maxRoutingFeeMsats < 0) {
            return AsyncTask.failed(new IllegalArgumentException("Invalid invoice amount or routing-fee limit"));
        }
        Instant requestExpiry = expiresAt == null ? Instant.now().plusSeconds(60) : expiresAt;
        if (!requestExpiry.isAfter(Instant.now())) {
            return AsyncTask.failed(new IllegalArgumentException("NWC request expiry must be in the future"));
        }

        return NGEPlatform
            .get()
            .wrapPromise((resolve, reject) -> {
                try {
                    super
                        .payInvoice(Objects.requireNonNull(invoice), amountMsats, requestExpiry)
                        .then(payment -> {
                            InvoiceValidator.validatePaymentPreimage(invoice, payment.preimage(), invoiceNetwork);
                            Long feesPaid = payment.feesPaid();
                            if (feesPaid != null && feesPaid < 0) throw new SecurityException("Invalid NWC routing fee");
                            resolve.accept(payment);
                            return null;
                        })
                        .catchException(error -> {
                            Throwable cause = error;
                            while (cause != null && !(cause instanceof NWCException)) cause = cause.getCause();
                            if (cause != null) {
                                String code = ((NWCException) cause).getCode();
                                reject.accept(
                                    new NWCException(
                                        isDefinitiveFailure(cause) ? code : "UNCERTAIN",
                                        "Wallet payment failed or its result is uncertain"
                                    )
                                );
                            } else {
                                reject.accept(new IllegalStateException("Wallet payment failed or its result is uncertain"));
                            }
                        });
                } catch (Exception error) {
                    reject.accept(new IllegalStateException("Wallet payment failed or its result is uncertain"));
                }
            });
    }
}
