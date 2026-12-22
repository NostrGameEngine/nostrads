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

import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.Test;
import org.ngengine.nostr4j.NostrPool;
import org.ngengine.nostr4j.signer.NostrKeyPairSigner;
import org.ngengine.nostrads.client.services.PenaltyStorage;
import org.ngengine.nostrads.client.services.delegate.DelegateService;
import org.ngengine.nostrads.client.services.delegate.Tracker;
import org.ngengine.platform.AsyncTask;
import org.ngengine.platform.NGEPlatform;

public class TestClickConfirmationApi {

    private static final String SECRET = "01".repeat(32);
    private static final String BID = "a".repeat(64);
    private static final String OFFER = "b".repeat(64);

    private static String signature(String secret, String bid, String offer, long timestamp) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(HexFormat.of().parseHex(secret), "HmacSHA256"));
        return HexFormat
            .of()
            .formatHex(
                mac.doFinal(("nostrads-click-v1\n" + bid + "\n" + offer + "\n" + timestamp).getBytes(StandardCharsets.UTF_8))
            );
    }

    @Test
    public void signatureBindsCampaignOfferAndTime() throws Exception {
        long timestamp = Instant.now().getEpochSecond();
        String signed = signature(SECRET, BID, OFFER, timestamp);
        assertTrue(ClickConfirmationApi.verify(SECRET, BID, OFFER, timestamp, signed));
        assertFalse(ClickConfirmationApi.verify("02".repeat(32), BID, OFFER, timestamp, signed));
        assertFalse(ClickConfirmationApi.verify(SECRET, OFFER, OFFER, timestamp, signed));
        assertFalse(ClickConfirmationApi.verify(SECRET, BID, BID, timestamp, signed));
        assertFalse(ClickConfirmationApi.verify(SECRET, BID, OFFER, timestamp + 1, signed));
        assertFalse(
            ClickConfirmationApi.verify(SECRET, BID, OFFER, timestamp - 301, signature(SECRET, BID, OFFER, timestamp - 301))
        );
    }

    @Test(timeout = 60000)
    public void servesSignedPostAndCorsWithoutAcceptingQueryCredentials() throws Exception {
        NostrPool pool = new NostrPool();
        Tracker tracker = new Tracker(NGEPlatform.get().getDataStore("confirmation-api-test-" + System.nanoTime(), "tracker"));
        AtomicInteger confirmations = new AtomicInteger();
        DelegateService service = new DelegateService(
            pool,
            NostrKeyPairSigner.generate(),
            null,
            null,
            null,
            new PenaltyStorage(NGEPlatform.get().getDataStore("confirmation-api-test-" + System.nanoTime(), "penalties")),
            tracker
        ) {
            @Override
            public AsyncTask<String> getClickConfirmationSecret(String bid, String offer) {
                return BID.equals(bid) && OFFER.equals(offer)
                    ? AsyncTask.completed(SECRET)
                    : AsyncTask.failed(new IllegalArgumentException("Unknown offer"));
            }

            @Override
            public void confirmClick(String bid, String offer) {
                confirmations.incrementAndGet();
            }
        };
        try (ClickConfirmationApi api = new ClickConfirmationApi(service, new InetSocketAddress("127.0.0.1", 0))) {
            api.start();
            String url = "http://127.0.0.1:" + api.getPort() + ClickConfirmationApi.PATH;
            Response preflight = send(url, "OPTIONS", null, null);
            assertEquals(204, preflight.statusCode());
            assertEquals("*", preflight.origin());
            assertEquals(405, send(url, "GET", null, null).statusCode());
            long timestamp = Instant.now().getEpochSecond();
            String body = "{\"bid_id\":\"" + BID + "\",\"offer_id\":\"" + OFFER + "\",\"timestamp\":" + timestamp + "}";
            String signed = signature(SECRET, BID, OFFER, timestamp);
            assertEquals(200, post(url, body, signed).statusCode());
            assertEquals(1, confirmations.get());
            assertEquals(401, post(url, body, "0".repeat(64)).statusCode());
            assertEquals(400, post(url, body.replace(Long.toString(timestamp), timestamp + ".5"), signed).statusCode());
            assertEquals(404, post(url + "?secret=not-allowed", body, signed).statusCode());
            assertEquals(413, post(url, "x".repeat(2049), signed).statusCode());
            assertEquals(1, confirmations.get());
        } finally {
            service.close();
            tracker.close();
            pool.close();
        }
    }

    private record Response(int statusCode, String origin) {}

    private static Response post(String url, String body, String signature) throws Exception {
        return send(url, "POST", body, signature);
    }

    private static Response send(String url, String method, String body, String signature) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) URI.create(url).toURL().openConnection(Proxy.NO_PROXY);
        connection.setConnectTimeout(2000);
        connection.setReadTimeout(5000);
        connection.setRequestMethod(method);
        connection.setRequestProperty("Connection", "close");
        try {
            if (body != null) {
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setRequestProperty("X-NostrAds-Signature", signature);
                connection.setDoOutput(true);
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                connection.setFixedLengthStreamingMode(bytes.length);
                try (var output = connection.getOutputStream()) {
                    output.write(bytes);
                }
            }
            int status = connection.getResponseCode();
            String origin = connection.getHeaderField("Access-Control-Allow-Origin");
            try (var input = status >= 400 ? connection.getErrorStream() : connection.getInputStream()) {
                if (input != null) input.readAllBytes();
            }
            return new Response(status, origin);
        } finally {
            connection.disconnect();
        }
    }
}
