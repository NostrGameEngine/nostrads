/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2026, Nostr Game Engine
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.client.services.display;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.Test;
import org.ngengine.nostr4j.NostrPool;
import org.ngengine.nostr4j.event.UnsignedNostrEvent;
import org.ngengine.nostr4j.signer.NostrKeyPairSigner;
import org.ngengine.nostrads.client.services.PenaltyStorage;
import org.ngengine.nostrads.protocol.AdBidEvent;
import org.ngengine.nostrads.protocol.types.AdTaxonomy;
import org.ngengine.platform.NGEPlatform;

public class TestImageOrigins {

    private final NostrKeyPairSigner signer = NostrKeyPairSigner.generate();
    private final ImageOrigins defaults = new ImageOrigins(ImageOrigins.DEFAULTS);

    private AdBidEvent bid(String type, String payload) throws Exception {
        UnsignedNostrEvent event = new UnsignedNostrEvent()
            .withKind(30100)
            .withTag("m", type)
            .withContent(NGEPlatform.get().toJSON(Map.of("payload", payload, "link", "https://shop.example/")));
        return new AdBidEvent(new AdTaxonomy(null), signer.sign(event).await());
    }

    @Test
    public void restrictsImagesToExactHttpsOrigins() throws Exception {
        for (String origin : ImageOrigins.DEFAULTS) {
            assertTrue(defaults.accepts(bid("image/png", origin + "/banner.png?size=large#preview")));
        }
        for (String url : List.of(
            "http://blossom.band/banner.png",
            "https://blossom.band:444/banner.png",
            "https://other.blossom.band/banner.png",
            "https://blossom.band.example/banner.png",
            "https://other.example@blossom.band/banner.png",
            "https://blossom.band@other.example/banner.png"
        )) {
            assertFalse(url, defaults.accepts(bid("image/png", url)));
        }
        assertTrue(defaults.accepts(bid("image/gif", "https://BLOSSOM.BAND:443/a.gif")));
    }

    @Test
    public void customListIsAnIndependentReplacement() throws Exception {
        List<String> origins = new ArrayList<>(List.of("https://cdn.example:8443/"));
        ImageOrigins custom = new ImageOrigins(origins);
        origins.clear();
        assertTrue(custom.accepts(bid("image/png", "https://cdn.example:8443/banner.png")));
        assertFalse(custom.accepts(bid("image/png", "https://cdn.example/banner.png")));
        assertFalse(custom.accepts(bid("image/png", "https://image.nostr.build/banner.png")));
        ImageOrigins empty = new ImageOrigins(List.of());
        assertFalse(empty.accepts(bid("image/png", "https://blossom.band/banner.png")));
        assertTrue(empty.accepts(bid("text/plain", "https://example.com")));
        for (String value : List.of("http://example.org", "https://example.org/path", "https://example.org?q=1", "*")) {
            assertThrows(IllegalArgumentException.class, () -> new ImageOrigins(List.of(value)));
        }
    }

    @Test(timeout = 10000)
    public void manualNegotiationChecksOriginsBeforeLookingUpTheDelegate() throws Exception {
        NostrPool pool = new NostrPool();
        try (
            AdsDisplayClient client = new AdsDisplayClient(
                pool,
                signer,
                new AdTaxonomy(null),
                new PenaltyStorage(null),
                (neg, offer, reason) -> {},
                List.of()
            )
        ) {
            AdBidEvent image = bid("image/png", "https://image.nostr.build/ad.png");
            Exception failure = assertThrows(
                Exception.class,
                () -> client.openNegotiation(signer.getPublicKey().await(), image, null).await()
            );
            Throwable cause = failure;
            while (cause.getCause() != null) cause = cause.getCause();
            assertEquals("Unsupported image origin", cause.getMessage());
        } finally {
            pool.clean();
        }
    }

    @Test
    public void resolves24242BlobsOnlyWhenBothOriginsAreAllowed() throws Exception {
        String origin = "https://24242.io";
        String cdn = "https://c.24242.io";
        String blob = "/012abc" + "e".repeat(58) + ".png";
        String payload = origin + blob + "?download=1#preview";
        AdBidEvent ad = bid("image/png", payload);
        assertEquals(cdn + "/012/abc" + blob, defaults.imageUrl(ad));
        assertEquals(payload, ad.getPayload());
        assertEquals(payload, new ImageOrigins(List.of(origin)).imageUrl(ad));
        assertNull(new ImageOrigins(List.of(cdn)).imageUrl(ad));
        assertNull(defaults.imageUrl(bid("image/png", "https://other.24242.io" + blob)));
        assertEquals(origin + "/file.png", defaults.imageUrl(bid("image/png", origin + "/file.png")));
    }

    @Test
    public void resolvesOnlyTheAdvertisersBlossomAliasToTheApprovedCdn() throws Exception {
        String blob = "/" + "a".repeat(64) + ".png";
        String origin = "https://" + signer.getPublicKey().await().asBech32() + ".blossom.band";
        AdBidEvent ad = bid("image/png", origin + blob);
        assertEquals("https://image.nostr.build/resp/orig" + blob, defaults.imageUrl(ad));
        assertEquals(origin + blob, ad.getPayload());
        assertNull(defaults.imageUrl(bid("image/png", "https://other.blossom.band" + blob)));
        assertNull(new ImageOrigins(List.of("https://blossom.band")).imageUrl(ad));
        assertEquals(origin + blob, new ImageOrigins(List.of(origin)).imageUrl(ad));
    }
}
