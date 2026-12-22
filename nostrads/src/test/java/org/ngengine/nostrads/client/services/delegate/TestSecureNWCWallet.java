/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.client.services.delegate;

import static org.junit.Assert.*;

import java.math.BigInteger;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import org.junit.Test;
import org.ngengine.bolt11.Bolt11;
import org.ngengine.bolt11.Bolt11Invoice;
import org.ngengine.bolt11.Bolt11NetworkType;
import org.ngengine.bolt11.Bolt11Tag;
import org.ngengine.bolt11.Bolt11TagName;
import org.ngengine.nostr4j.NostrFilter;
import org.ngengine.nostr4j.NostrPool;
import org.ngengine.nostr4j.NostrRelay;
import org.ngengine.nostr4j.event.SignedNostrEvent;
import org.ngengine.nostr4j.event.UnsignedNostrEvent;
import org.ngengine.nostr4j.keypair.NostrKeyPair;
import org.ngengine.nostr4j.keypair.NostrPrivateKey;
import org.ngengine.nostr4j.keypair.NostrPublicKey;
import org.ngengine.nostr4j.proto.NostrMessageAck;
import org.ngengine.nostr4j.signer.NostrKeyPairSigner;
import org.ngengine.nostr4j.signer.NostrSigner;
import org.ngengine.platform.AsyncTask;
import org.ngengine.platform.NGEUtils;
import org.ngengine.wallets.PayResponse;
import org.ngengine.wallets.nip47.NWCException;
import org.ngengine.wallets.nip47.NWCUri;
import org.ngengine.wallets.nip47.NWCWallet;

public class TestSecureNWCWallet {

    @Test
    public void acceptsAndReturnsActualFeesAboveReservation() throws Exception {
        byte[] preimage = new byte[32];
        for (int i = 0; i < preimage.length; i++) preimage[i] = (byte) i;
        String preimageHex = NGEUtils.bytesToHex(preimage);
        String paymentHash = NGEUtils.bytesToHex(MessageDigest.getInstance("SHA-256").digest(preimage));
        Bolt11Invoice invoice = new Bolt11Invoice();
        invoice.setNetwork(Bolt11NetworkType.MAINNET);
        invoice.setTimestamp(Instant.now());
        invoice.setMillisatoshis(BigInteger.valueOf(21000));
        invoice.setTags(
            List.of(
                Bolt11Tag.of(Bolt11TagName.PAYMENT_HASH, paymentHash),
                Bolt11Tag.of(Bolt11TagName.PAYMENT_SECRET, "22".repeat(32)),
                Bolt11Tag.of(Bolt11TagName.DESCRIPTION, "Test payout"),
                Bolt11Tag.of(Bolt11TagName.EXPIRY, 3600)
            )
        );
        String paymentRequest = Bolt11.sign(invoice, NostrPrivateKey.generate().asHex()).getPaymentRequest();
        NostrPrivateKey walletKey = NostrPrivateKey.generate();
        NostrKeyPairSigner walletSigner = new NostrKeyPairSigner(new NostrKeyPair(walletKey));
        NWCUri uri = new NWCUri(walletKey.getPublicKey(), List.of(), NostrPrivateKey.generate().asHex(), null);
        WalletPool pool = new WalletPool(walletSigner, uri.getSigner().getPublicKey().await(), preimageHex);
        SecureNWCWallet wallet = new SecureNWCWallet(pool, uri);
        try {
            PayResponse response = wallet
                .payInvoice(paymentRequest, 21000, 10000, Instant.now().plusSeconds(60), Bolt11NetworkType.MAINNET)
                .await();
            assertEquals(preimageHex, response.preimage());
            assertEquals(Long.valueOf(15000), response.feesPaid());
            assertEquals("nip44_v2", pool.publishedRequest.getFirstTagFirstValue("encryption"));
        } finally {
            wallet.close();
        }
    }

    @Test
    public void uncertainWalletErrorsCannotReleaseReservedFunds() {
        for (String code : List.of("INTERNAL", "OTHER", "PAYMENT_FAILED", "UNCERTAIN", "unknown")) {
            assertFalse(code, SecureNWCWallet.isDefinitiveFailure(new NWCException(code, "Test")));
        }
        for (String code : List.of(
            "RATE_LIMITED",
            "NOT_IMPLEMENTED",
            "INSUFFICIENT_BALANCE",
            "QUOTA_EXCEEDED",
            "RESTRICTED",
            "UNAUTHORIZED",
            "UNSUPPORTED_ENCRYPTION"
        )) {
            assertTrue(code, SecureNWCWallet.isDefinitiveFailure(new IllegalStateException(new NWCException(code, "Test"))));
        }
        assertFalse(SecureNWCWallet.isDefinitiveFailure(new IllegalStateException("No wallet response")));
    }

    @Test(timeout = 10000)
    public void preservesSafeErrorCodesAndRedactsWalletMessages() throws Exception {
        NostrPrivateKey walletKey = NostrPrivateKey.generate();
        NostrKeyPairSigner signer = new NostrKeyPairSigner(new NostrKeyPair(walletKey));
        for (String code : List.of("INTERNAL", "PAYMENT_FAILED", "QUOTA_EXCEEDED")) {
            NWCUri uri = new NWCUri(walletKey.getPublicKey(), List.of(), NostrPrivateKey.generate().asHex(), null);
            WalletPool pool = new WalletPool(signer, uri.getSigner().getPublicKey().await(), "unused");
            pool.errorCode = code;
            SecureNWCWallet wallet = new SecureNWCWallet(pool, uri);
            try {
                Exception error = assertThrows(
                    Exception.class,
                    () ->
                        wallet.payInvoice("unused", 1000, 10, Instant.now().plusSeconds(60), Bolt11NetworkType.MAINNET).await()
                );
                assertFalse(error.toString().contains("secret wallet detail"));
                assertEquals("QUOTA_EXCEEDED".equals(code), SecureNWCWallet.isDefinitiveFailure(error));
            } finally {
                wallet.close();
            }
        }
    }

    private static final class WalletPool extends NostrPool {

        private final NostrKeyPairSigner wallet;
        private final NostrPublicKey client;
        private final String preimage;
        private String errorCode;
        private Consumer<SignedNostrEvent> publishRequest;
        private final AsyncTask<SignedNostrEvent> published = AsyncTask.create((resolve, reject) -> publishRequest = resolve);
        private SignedNostrEvent publishedRequest;

        WalletPool(NostrKeyPairSigner wallet, NostrPublicKey client, String preimage) {
            this.wallet = wallet;
            this.client = client;
            this.preimage = preimage;
        }

        @Override
        public AsyncTask<NostrRelay> ensureRelay(String relay) {
            return AsyncTask.completed(null);
        }

        @Override
        public AsyncTask<List<SignedNostrEvent>> fetch(NostrFilter filter, int limit, Duration timeout) {
            if (filter.getKinds().contains(NWCWallet.INFO_KIND)) {
                return wallet
                    .sign(
                        new UnsignedNostrEvent()
                            .withKind(NWCWallet.INFO_KIND)
                            .withTag("encryption", "nip44_v2")
                            .withContent("pay_invoice")
                    )
                    .then(event -> List.of(event));
            }
            return published.compose(request ->
                wallet
                    .decrypt(request.getContent(), client, NostrSigner.EncryptAlgo.NIP44)
                    .compose(plaintext -> {
                        assertTrue(plaintext.contains("\"method\":\"pay_invoice\""));
                        String result =
                            "{\"result_type\":\"pay_invoice\",\"error\":null,\"result\":{\"preimage\":\"" +
                            preimage +
                            "\",\"fees_paid\":15000}}";
                        if (errorCode != null) {
                            result =
                                "{\"result_type\":\"pay_invoice\",\"error\":{\"code\":\"" +
                                errorCode +
                                "\",\"message\":\"secret wallet detail\"},\"result\":null}";
                        }
                        return wallet
                            .encrypt(result, client, NostrSigner.EncryptAlgo.NIP44)
                            .compose(encrypted ->
                                wallet.sign(
                                    new UnsignedNostrEvent()
                                        .withKind(NWCWallet.RESPONSE_KIND)
                                        .withTag("e", request.getId())
                                        .withTag("p", client.asHex())
                                        .withContent(encrypted)
                                )
                            )
                            .then(event -> List.of(event));
                    })
            );
        }

        @Override
        public AsyncTask<List<AsyncTask<NostrMessageAck>>> publish(SignedNostrEvent event) {
            publishedRequest = event;
            publishRequest.accept(event);
            return AsyncTask.completed(Collections.emptyList());
        }
    }
}
