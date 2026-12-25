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
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.ngengine.nostrads.client.services.delegate.ClickReceiver;
import org.ngengine.platform.AsyncTask;
import org.ngengine.platform.NGEPlatform;

public class TestClickConfirmationApi {

    private static final String SECRET = "01".repeat(32);
    private static final String BID = "a".repeat(64);
    private static final String OFFER = "b".repeat(64);

    @Test(timeout = 60000)
    public void servesInteractionPostAndCorsWithoutAcceptingQueryCredentials() throws Exception {
        AtomicInteger confirmations = new AtomicInteger();
        ClickReceiver service = new ClickReceiver() {
            @Override
            public String confirmationRevision(String author, String d, String offer) {
                if (!BID.equals(author) || !"creative".equals(d) || !OFFER.equals(offer)) throw new IllegalArgumentException();
                return BID;
            }

            @Override
            public AsyncTask<String> getClickConfirmationSecret(String bid, String offer) {
                return AsyncTask.completed(SECRET);
            }

            @Override
            public void confirmClick(String bid, String offer) {
                confirmations.incrementAndGet();
            }
        };
        String path = "/api/v2/conversions/record%20visit";
        try (
            ClickConfirmationApi api = new ClickConfirmationApi(
                service,
                new InetSocketAddress("127.0.0.1", 0),
                "https://delegate.example" + path
            )
        ) {
            api.start();
            String origin = "http://127.0.0.1:" + api.getPort();
            String url = origin + path;
            assertEquals(404, send(origin + "/confirm", "OPTIONS", null).statusCode());
            assertEquals(404, send(url + "/extra", "OPTIONS", null).statusCode());
            Response preflight = send(url, "OPTIONS", null);
            assertEquals(204, preflight.statusCode());
            assertEquals("*", preflight.origin());
            assertEquals(405, send(url, "GET", null).statusCode());
            String body = NGEPlatform
                .get()
                .toJSON(java.util.Map.of("author", BID, "d", "creative", "offer_id", OFFER, "secret", SECRET));
            assertEquals(200, send(url, "POST", body).statusCode());
            assertEquals(401, send(url, "POST", body.replace(SECRET, "0".repeat(64))).statusCode());
            assertEquals(404, send(url, "POST", body.replace(BID, OFFER)).statusCode());
            assertEquals(404, send(url, "POST", body.replace("creative", "unknown")).statusCode());
            assertEquals(404, send(url, "POST", body.replace(OFFER, BID)).statusCode());
            assertEquals(400, send(url, "POST", "{}").statusCode());
            assertEquals(404, send(url + "?secret=not-allowed", "POST", body).statusCode());
            assertEquals(413, send(url, "POST", "x".repeat(2049)).statusCode());
            assertEquals(1, confirmations.get());
        }
    }

    private record Response(int statusCode, String origin) {}

    private static Response send(String url, String method, String body) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) URI.create(url).toURL().openConnection(Proxy.NO_PROXY);
        connection.setConnectTimeout(2000);
        connection.setReadTimeout(5000);
        connection.setRequestMethod(method);
        connection.setRequestProperty("Connection", "close");
        try {
            if (body != null) {
                connection.setRequestProperty("Content-Type", "application/json");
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
