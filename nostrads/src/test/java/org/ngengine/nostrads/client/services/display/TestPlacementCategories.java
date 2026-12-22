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

import java.util.List;
import org.junit.Test;
import org.ngengine.nostr4j.event.UnsignedNostrEvent;
import org.ngengine.nostr4j.keypair.NostrPublicKey;
import org.ngengine.nostr4j.signer.NostrKeyPairSigner;
import org.ngengine.nostrads.protocol.AdBidEvent;
import org.ngengine.nostrads.protocol.types.AdAspectRatio;
import org.ngengine.nostrads.protocol.types.AdMimeType;
import org.ngengine.nostrads.protocol.types.AdPriceSlot;
import org.ngengine.nostrads.protocol.types.AdTaxonomy;

public class TestPlacementCategories {

    private Adspace slot(NostrPublicKey app) {
        return new Adspace(app, app, AdAspectRatio.RATIO_1_1, AdPriceSlot.BTC1_000, List.of(AdMimeType.TEXT_PLAIN));
    }

    @Test
    public void boostsMatchingIdsAcrossTaxonomiesAndKeepsStrictQueuesSeparate() throws Exception {
        NostrKeyPairSigner signer = NostrKeyPairSigner.generate();
        NostrPublicKey app = signer.getPublicKey().await();
        AdTaxonomy catalog = new AdTaxonomy();
        AdTaxonomy minimal = new AdTaxonomy(null);
        UnsignedNostrEvent event = new UnsignedNostrEvent()
            .withKind(30100)
            .withTag("s", "256x256")
            .withTag("S", "1:1")
            .withTag("t", "680")
            .withContent("{\"bid\":1000}");
        RankedAd ad = new RankedAd(new AdBidEvent(minimal, signer.sign(event).await()));
        Adspace preferred = slot(app);
        double baseline = ad.getContextualScore(preferred, 256, 256);
        assertTrue(baseline > 0);
        preferred.withCategory(catalog.getById("150"));
        assertEquals(baseline, ad.getContextualScore(preferred, 256, 256), 0.00001);
        preferred.withCategory(catalog.getById("680"));
        assertFalse(preferred.isCategoryRequired());
        assertEquals(1.2 * baseline, ad.getContextualScore(preferred, 256, 256), 0.00001);

        Adspace required = slot(app);
        required.setCategories(preferred.getCategories());
        assertEquals(preferred, required);
        required.setRequireCategory(true);
        assertNotEquals(preferred, required);
        assertTrue(required.isCategoryRequired());
        required.setCategories(List.of());
        assertFalse(required.isCategoryRequired());
    }
}
