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

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.ngengine.nostrads.client.services.delegate.ClickReceiver;
import org.ngengine.nostrads.protocol.AdProfileMetadata;
import org.ngengine.platform.NGEPlatform;

/**
 * Binds an interaction to the accepted offer, advertiser and creative. Secrets stay out of URLs.
 */
public final class ClickConfirmationApi implements AutoCloseable {

    private final String path;
    private final ClickReceiver delegate;
    private final HttpServer server;
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(
        2,
        8,
        30,
        TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(128)
    );

    public ClickConfirmationApi(ClickReceiver delegate, InetSocketAddress address, String endpoint) throws IOException {
        URI uri = URI.create(AdProfileMetadata.confirmationEndpoint(endpoint));
        String rawPath = URI.create(uri.toASCIIString()).getRawPath();
        this.path = rawPath.isEmpty() ? "/" : rawPath;
        this.delegate = delegate;
        server = HttpServer.create(address, 64);
        server.setExecutor(executor);
        // HttpServer matches prefixes. Check the exact encoded path before handling CORS or a confirmation.
        server.createContext("/", this::handle);
    }

    public void start() {
        server.start();
    }

    public int getPort() {
        return server.getAddress().getPort();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "POST, OPTIONS");
            exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            if (!path.equals(exchange.getRequestURI().getRawPath()) || exchange.getRequestURI().getRawQuery() != null) {
                respond(exchange, 404, "not_found");
                return;
            }
            if ("OPTIONS".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            if (!"POST".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "POST, OPTIONS");
                respond(exchange, 405, "method_not_allowed");
                return;
            }
            String type = exchange.getRequestHeaders().getFirst("Content-Type");
            if (type == null || !type.split(";", 2)[0].trim().equalsIgnoreCase("application/json")) {
                respond(exchange, 415, "application_json_required");
                return;
            }
            byte[] bytes = exchange.getRequestBody().readNBytes(2049);
            if (bytes.length > 2048) {
                respond(exchange, 413, "request_too_large");
                return;
            }
            String author;
            String creative;
            String offerId;
            String supplied;
            try {
                Map<?, ?> body = NGEPlatform.get().fromJSON(new String(bytes, StandardCharsets.UTF_8), Map.class);
                author = (String) body.get("author");
                creative = (String) body.get("d");
                offerId = (String) body.get("offer_id");
                supplied = (String) body.get("secret");
                if (
                    body.size() != 4 ||
                    !author.matches("[0-9a-f]{64}") ||
                    creative.isBlank() ||
                    creative.length() > 256 ||
                    !offerId.matches("[0-9a-f]{64}") ||
                    !supplied.matches("[0-9a-f]{64}")
                ) {
                    throw new IllegalArgumentException();
                }
            } catch (Exception error) {
                respond(exchange, 400, "invalid_confirmation");
                return;
            }
            String bidId;
            String secret;
            try {
                bidId = delegate.confirmationRevision(author, creative, offerId);
                secret = delegate.getClickConfirmationSecret(bidId, offerId).await();
            } catch (Exception error) {
                respond(exchange, 404, "unknown_or_expired_offer");
                return;
            }
            if (
                secret == null ||
                !MessageDigest.isEqual(secret.getBytes(StandardCharsets.UTF_8), supplied.getBytes(StandardCharsets.UTF_8))
            ) {
                respond(exchange, 401, "invalid_secret");
                return;
            }
            try {
                delegate.confirmClick(bidId, offerId);
            } catch (IllegalArgumentException error) {
                respond(exchange, 404, "unknown_or_expired_offer");
                return;
            } catch (Exception error) {
                respond(exchange, 503, "confirmation_unavailable");
                return;
            }
            respond(exchange, 200, "confirmed");
        } finally {
            exchange.close();
        }
    }

    private static void respond(HttpExchange exchange, int status, String result) throws IOException {
        byte[] bytes = ("{\"status\":\"" + result + "\"}").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    @Override
    public void close() {
        server.stop(1);
        executor.shutdownNow();
    }
}
