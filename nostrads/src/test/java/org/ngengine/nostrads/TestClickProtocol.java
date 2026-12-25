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

package org.ngengine.nostrads;

import static org.junit.Assert.*;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.junit.Test;
import org.ngengine.nostr4j.event.UnsignedNostrEvent;
import org.ngengine.nostr4j.signer.NostrKeyPairSigner;
import org.ngengine.nostrads.protocol.AdBidEvent;
import org.ngengine.nostrads.protocol.AdBidFilter;
import org.ngengine.nostrads.protocol.AdProfileMetadata;
import org.ngengine.nostrads.protocol.types.AdTaxonomy;
import org.ngengine.platform.NGEPlatform;

public class TestClickProtocol {

    private AdBidEvent bid(String action, Object confirmation, String link) throws Exception {
        return bid(action, confirmation, link, null);
    }

    private AdBidEvent bid(String action, Object confirmation, String link, Object routingFee) throws Exception {
        NostrKeyPairSigner signer = NostrKeyPairSigner.generate();
        Map<String, Object> content = new HashMap<>(
            Map.of(
                "description",
                "Test click",
                "payload",
                "Text ad",
                "link",
                link,
                "bid",
                1000,
                "hold_time",
                900,
                "max_payouts",
                3,
                "payout_reset_interval",
                3600
            )
        );
        if (confirmation != null) content.put("interaction_confirmation", confirmation);
        if (routingFee != null) content.put("max_routing_fee_msats", routingFee);
        return new AdBidEvent(
            new AdTaxonomy(),
            signer
                .sign(
                    new UnsignedNostrEvent()
                        .withKind(30100)
                        .withTag("d", "click-test")
                        .withTag("k", action)
                        .withTag("m", "text/plain")
                        .withTag("D", signer.getPublicKey().await().asHex())
                        .withTag("f", "BTC1_000")
                        .withTag("s", "480x60")
                        .withTag("S", "8:1")
                        .withExpiration(Instant.now().plusSeconds(3600))
                        .withContent(NGEPlatform.get().toJSON(content))
                )
                .await()
        );
    }

    @Test
    public void validatesCampaignRoutingFee() throws Exception {
        assertNull(bid("interaction", null, "https://example.com/").getMaxRoutingFeeMsats());
        assertEquals(Long.valueOf(0), bid("interaction", null, "https://example.com/", 0).getMaxRoutingFeeMsats());
        assertEquals(Long.valueOf(10000), bid("interaction", null, "https://example.com/", 10000).getMaxRoutingFeeMsats());
        for (Object invalid : new Object[] { -1, 1.5, "10000", 9007199254740992L }) {
            assertFalse(bid("interaction", null, "https://example.com/", invalid).isValid());
        }
    }

    @Test
    public void acceptsOnlyClickCampaigns() throws Exception {
        AdBidEvent click = bid("interaction", null, "https://example.com/?existing=1#section");
        click.checkValid();
        assertTrue(new AdBidFilter().matches(click));
        for (String legacy : new String[] { "link", "action", "view", "attention", "CLICK" }) {
            AdBidEvent invalid = bid(legacy, null, "https://example.com/");
            assertFalse(invalid.isValid());
            assertFalse(new AdBidFilter().matches(invalid));
        }
    }

    @Test
    public void landingPageDoesNotRequireATemplate() throws Exception {
        AdBidEvent confirmed = bid("interaction", true, "https://example.com/landing?existing=1#section");
        confirmed.checkValid();
        assertTrue(confirmed.requiresClickConfirmation());
        assertTrue(bid("interaction", true, "https://example.com/landing").isValid());
        assertFalse(bid("interaction", "true", "https://example.com/landing").isValid());
        assertFalse(bid("interaction", true, "https://example.com/#nostrads-bid-d=spoof").isValid());
        assertFalse(bid("interaction", true, "https://example.com/?nostrads_offer=$OFFER_ID").isValid());
    }

    @Test
    public void capabilityEndpointCannotContainCredentialsOrQuerySecrets() {
        for (String path : new String[] { "", "/", "/confirm", "/api/track/order", "/foo/bar/", "/convert%20now" }) {
            String url = "https://delegate.example" + path;
            assertEquals(url, AdProfileMetadata.confirmationEndpoint(url));
        }
        for (String invalid : new String[] {
            "http://delegate.example/confirm",
            "https://delegate.example/confirm?secret=x",
            "https://user:pass@delegate.example/confirm",
            "https://delegate.example/confirm#fragment",
            "https://delegate.example/foo/%2e./bar",
            "https://delegate.example/foo/../bar",
            "https://delegate.example:99999/bar",
        }) {
            assertThrows(IllegalArgumentException.class, () -> AdProfileMetadata.confirmationEndpoint(invalid));
        }
    }
}
