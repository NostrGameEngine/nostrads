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

package org.ngengine.nostrads.protocol.negotiation;

import java.util.Map;
import org.ngengine.nostr4j.event.SignedNostrEvent;
import org.ngengine.nostr4j.signer.NostrSigner;
import org.ngengine.platform.AsyncTask;

public class AdPaymentRequestEvent extends AdNegotiationEvent {

    public AdPaymentRequestEvent(NostrSigner signer, SignedNostrEvent event, AdOfferEvent offer, Map<String, Object> content) {
        super(event, offer, content);
    }

    @Override
    public void checkValid() throws Exception {
        super.checkValid();
        Object msg = getMessage();
        if (msg == null) {
            throw new Exception("Payment request must have a message");
        }
    }

    public static class PaymentRequestBuilder extends AdNegotiationEvent.Builder<AdPaymentRequestEvent> {

        private static final Factory<AdPaymentRequestEvent> cstr = new Factory<AdPaymentRequestEvent>() {
            @Override
            public AdPaymentRequestEvent create(
                NostrSigner signer,
                SignedNostrEvent event,
                AdOfferEvent offer,
                Map<String, Object> content
            ) {
                return new AdPaymentRequestEvent(signer, event, offer, content);
            }
        };

        private int difficulty;

        public AsyncTask<AdPaymentRequestEvent> build(NostrSigner signer, AdOfferEvent offer, int difficulty) {
            if (difficulty < 0) throw new IllegalArgumentException("Negative payment difficulty");
            this.difficulty = difficulty;
            return build(signer, offer);
        }

        @Override
        protected AsyncTask<SignedNostrEvent> sign(NostrSigner signer) {
            return difficulty == 0 ? super.sign(signer) : signer.powSign(event, difficulty);
        }

        public PaymentRequestBuilder() {
            super(cstr, "payment_request");
        }
    }
}
