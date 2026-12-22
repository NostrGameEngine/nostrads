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
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.ngengine.nostr4j.NostrFilter;
import org.ngengine.nostr4j.event.SignedNostrEvent;
import org.ngengine.nostr4j.event.UnsignedNostrEvent;
import org.ngengine.nostr4j.signer.NostrKeyPairSigner;
import org.ngengine.nostrads.protocol.AdBidEvent;
import org.ngengine.nostrads.protocol.types.AdTaxonomy;
import org.ngengine.nostrads.security.VerifiedNostrPool;
import org.ngengine.platform.AsyncTask;

public class TestDelegateModeration {

    @Test
    public void disabledByDefaultAndRechecksLateLabels() throws Exception {
        NostrKeyPairSigner moderator = NostrKeyPairSigner.generate();
        String key = moderator.getPublicKey().await().asHex();
        AdBidEvent bid = new AdBidEvent(
            new AdTaxonomy(),
            NostrKeyPairSigner.generate().sign(new UnsignedNostrEvent().withKind(30100).withContent("{}")).await()
        );
        List<String> rules = List.of("example.spam=clear");
        SignedNostrEvent label = moderator
            .sign(
                new UnsignedNostrEvent()
                    .withKind(1985)
                    .withTag("e", bid.getId())
                    .withTag("L", "example.spam")
                    .withTag("l", "clear", "example.spam")
                    .withContent("")
            )
            .await();
        AtomicInteger queries = new AtomicInteger();
        VerifiedNostrPool pool = new VerifiedNostrPool() {
            @Override
            public AsyncTask<List<SignedNostrEvent>> fetch(NostrFilter filter, int limit, boolean eose, Duration timeout) {
                assertTrue(filter.matches(label));
                return AsyncTask.completed(queries.incrementAndGet() == 1 ? List.of() : List.of(label));
            }
        };
        try {
            assertTrue(DelegateServer.moderationFilter(pool, null, null).apply(bid).await());
            assertEquals(0, queries.get());
            assertThrows(IllegalArgumentException.class, () -> DelegateServer.moderationFilter(pool, key, null));
            assertThrows(IllegalArgumentException.class, () -> DelegateServer.moderationFilter(pool, null, rules));
            var filter = DelegateServer.moderationFilter(pool, key, rules);
            assertFalse(filter.apply(bid).await());
            assertTrue(filter.apply(bid).await());
            assertEquals(2, queries.get());
        } finally {
            pool.close();
        }
    }
}
