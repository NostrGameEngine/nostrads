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

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;
import org.ngengine.nostr4j.NostrFilter;
import org.ngengine.nostr4j.NostrPool;
import org.ngengine.nostr4j.event.SignedNostrEvent;
import org.ngengine.nostr4j.event.UnsignedNostrEvent;
import org.ngengine.nostr4j.signer.NostrKeyPairSigner;
import org.ngengine.nostrads.client.services.display.ModerationLabels;
import org.ngengine.nostrads.protocol.AdBidEvent;
import org.ngengine.nostrads.protocol.types.AdTaxonomy;
import org.ngengine.platform.AsyncTask;

public class TestModerationLabels {

    private static final String TARGET = "a".repeat(64);
    private static final Instant NOW = Instant.ofEpochSecond(1800000000L);

    private SignedNostrEvent label(NostrKeyPairSigner signer, String target, String verdict, Instant at, long expiry)
        throws Exception {
        return signer
            .sign(
                new UnsignedNostrEvent()
                    .withKind(1985)
                    .createdAt(at)
                    .withTag("e", target)
                    .withTag("L", "example.rating")
                    .withTag("l", verdict, "example.rating")
                    .withTag("expiration", Long.toString(expiry))
                    .withContent("")
            )
            .await();
    }

    @Test
    public void acceptsAnyConfiguredValueInABatchWithoutExpiry() throws Exception {
        NostrKeyPairSigner signer = NostrKeyPairSigner.generate();
        ModerationLabels policy = new ModerationLabels(signer.getPublicKey().await(), List.of("media=ok", "media=safe"));
        UnsignedNostrEvent batch = new UnsignedNostrEvent()
            .withKind(1985)
            .createdAt(NOW)
            .withTag("e", "0".repeat(64))
            .withTag("e", TARGET)
            .withTag("L", "media")
            .withTag("l", "safe", "media")
            .withContent("");
        assertTrue(policy.approves(TARGET, List.of(signer.sign(batch).await()), NOW));
        batch.withTag("l", "unknown", "media");
        assertFalse(policy.approves(TARGET, List.of(signer.sign(batch).await()), NOW));
        org.junit.Assert.assertThrows(
            IllegalArgumentException.class,
            () -> new ModerationLabels(signer.getPublicKey().await(), List.of("media"))
        );
    }

    @Test
    public void trustsOnlySignedMatchingUnexpiredLatestVerdicts() throws Exception {
        NostrKeyPairSigner moderator = NostrKeyPairSigner.generate();
        NostrKeyPairSigner stranger = NostrKeyPairSigner.generate();
        var key = moderator.getPublicKey().await();
        ModerationLabels policy = new ModerationLabels(key, List.of("example.rating=approve"));
        SignedNostrEvent yes = label(moderator, TARGET, "approve", NOW.minusSeconds(5), NOW.getEpochSecond() + 60);
        SignedNostrEvent no = label(moderator, TARGET, "reject", NOW.minusSeconds(2), NOW.getEpochSecond() + 60);
        assertTrue(policy.approves(TARGET, List.of(yes), NOW));
        var withRelayHint = moderator
            .sign(
                new UnsignedNostrEvent()
                    .withKind(1985)
                    .createdAt(NOW)
                    .withTag("e", TARGET, "wss://relay.example")
                    .withTag("L", "example.rating")
                    .withTag("l", "approve", "example.rating")
                    .withTag("expiration", Long.toString(NOW.getEpochSecond() + 60))
                    .withContent("")
            )
            .await();
        assertTrue(policy.approves(TARGET, List.of(withRelayHint), NOW));
        assertFalse(policy.approves(TARGET, List.of(yes, no), NOW));
        assertFalse(policy.approves(TARGET, List.of(label(stranger, TARGET, "approve", NOW, NOW.getEpochSecond() + 60)), NOW));
        assertFalse(policy.approves("b".repeat(64), List.of(yes), NOW));
        assertFalse(policy.approves(TARGET, List.of(yes), NOW.plusSeconds(60)));
        Map<String, Object> forged = new HashMap<>(yes.toMap());
        forged.put("content", "modified");
        assertFalse(policy.approves(TARGET, List.of(new SignedNostrEvent(forged)), NOW));
    }

    @Test
    public void aRejectWinsTiesAndAnExpiredNewerApprovalDoesNotReviveAnOlderOne() throws Exception {
        NostrKeyPairSigner moderator = NostrKeyPairSigner.generate();
        var key = moderator.getPublicKey().await();
        ModerationLabels policy = new ModerationLabels(key, List.of("example.rating=approve"));
        long later = NOW.getEpochSecond() + 60;
        var yes = label(moderator, TARGET, "approve", NOW.minusSeconds(10), later);
        var tieReject = label(moderator, TARGET, "reject", NOW.minusSeconds(10), later);
        for (List<SignedNostrEvent> order : List.of(List.of(yes, tieReject), List.of(tieReject, yes))) assertFalse(
            policy.approves(TARGET, order, NOW)
        );
        var expiredNewer = label(moderator, TARGET, "approve", NOW.minusSeconds(5), NOW.getEpochSecond());
        assertFalse(policy.approves(TARGET, List.of(yes, expiredNewer), NOW));
        var expiredTie = label(moderator, TARGET, "approve", NOW.minusSeconds(10), NOW.getEpochSecond());
        assertFalse(policy.approves(TARGET, List.of(yes, expiredTie), NOW));
        assertFalse(policy.approves(TARGET, List.of(expiredTie, yes), NOW));
        assertFalse(policy.approves(TARGET, new ArrayList<>(), NOW));
    }

    @Test
    public void optInFilterQueriesForTheSelectedModeratorAndCampaign() throws Exception {
        NostrKeyPairSigner moderator = NostrKeyPairSigner.generate();
        NostrKeyPairSigner advertiser = NostrKeyPairSigner.generate();
        var bid = new AdBidEvent(
            new AdTaxonomy(),
            advertiser.sign(new UnsignedNostrEvent().withKind(30100).withContent("{}")).await()
        );
        Instant now = Instant.now();
        var verdict = label(moderator, bid.getId(), "approve", now, now.getEpochSecond() + 60);
        class FakePool extends NostrPool {

            List<SignedNostrEvent> result = List.of(verdict);
            NostrFilter query;

            @Override
            public AsyncTask<List<SignedNostrEvent>> fetch(NostrFilter filter, int limit, boolean eose, Duration timeout) {
                query = filter;
                assertEquals(256, limit);
                assertTrue(eose);
                return AsyncTask.completed(result);
            }
        }
        FakePool pool = new FakePool();
        try {
            var filter = ModerationLabels.filter(pool, moderator.getPublicKey().await(), List.of("example.rating=approve"));
            assertTrue(filter.apply(bid).await());
            assertTrue(pool.query.matches(verdict));
            pool.result = List.of();
            assertFalse(filter.apply(bid).await());
            pool.result = java.util.Collections.nCopies(256, verdict);
            assertFalse(filter.apply(bid).await());
        } finally {
            pool.close();
        }
    }
}
