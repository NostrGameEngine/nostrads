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

import java.io.*;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.Test;
import org.ngengine.nostr4j.NostrPool;
import org.ngengine.nostr4j.NostrRelay;
import org.ngengine.nostr4j.event.SignedNostrEvent;
import org.ngengine.nostr4j.event.UnsignedNostrEvent;
import org.ngengine.nostr4j.signer.NostrKeyPairSigner;
import org.ngengine.nostrads.client.AdNetwork;
import org.ngengine.nostrads.client.services.display.ModerationLabels;
import org.ngengine.nostrads.protocol.AdBidEvent;
import org.ngengine.nostrads.protocol.types.AdTaxonomy;
import org.ngengine.platform.NGEPlatform;

public class TestModerationRelay {

    @Test(timeout = 60000)
    public void retrievesAndEnforcesVerdictsFromALoopbackRelay() throws Exception {
        String property = "nge-platforms.allowLoopbackInURIs";
        String previous = System.getProperty(property);
        System.setProperty(property, "true");
        try {
            NGEPlatform.get().toJSON(Map.of("warm", true));
            NostrKeyPairSigner advertiser = NostrKeyPairSigner.generate();
            NostrKeyPairSigner moderator = NostrKeyPairSigner.generate();
            AdBidEvent bid = new AdBidEvent(
                new AdTaxonomy(),
                advertiser.sign(new UnsignedNostrEvent().withKind(30100).withContent("{}")).await()
            );
            Instant now = Instant.now().minusSeconds(4);
            SignedNostrEvent yes = label(moderator, bid.getId(), "approve", now);
            SignedNostrEvent no = label(moderator, bid.getId(), "reject", now.plusSeconds(1));
            try (FakeRelay relay = new FakeRelay(yes.toMap())) {
                NostrPool pool = AdNetwork.openRelayPool(List.of("ws://127.0.0.1:" + relay.port()));
                try {
                    assertEquals(1, pool.getRelays().size());
                    NostrRelay endpoint = pool.getRelays().get(0);
                    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
                    while (!endpoint.isConnected() && System.nanoTime() < deadline) Thread.sleep(25);
                    assertTrue("relay connection timed out", endpoint.isConnected());
                    var filter = ModerationLabels.filter(
                        pool,
                        moderator.getPublicKey().await(),
                        List.of("example.rating=approve")
                    );
                    assertTrue("approved label was not accepted", filter.apply(bid).await());
                    relay.response = no.toMap();
                    assertFalse("rejected label was accepted", filter.apply(bid).await());
                    var selected = List.of("example.domains", "example.spam");
                    var perRule = ModerationLabels.filter(
                        pool,
                        moderator.getPublicKey().await(),
                        List.of("example.domains=no-match", "example.spam=no-match")
                    );
                    var current = new UnsignedNostrEvent()
                        .withKind(1985)
                        .withContent("")
                        .createdAt(now)
                        .withTag("e", "0".repeat(64))
                        .withTag("e", bid.getId())
                        .withTag("expiration", Long.toString(now.plusSeconds(60).getEpochSecond()))
                        .withTag("L", selected.get(0))
                        .withTag("l", "no-match", selected.get(0));
                    relay.response = moderator.sign(current).await().toMap();
                    assertFalse("missing second approval", perRule.apply(bid).await());
                    var second = new UnsignedNostrEvent()
                        .withKind(1985)
                        .withContent("")
                        .createdAt(now)
                        .withTag("e", "0".repeat(64))
                        .withTag("e", bid.getId())
                        .withTag("expiration", Long.toString(now.plusSeconds(60).getEpochSecond()))
                        .withTag("L", selected.get(1))
                        .withTag("l", "no-match", selected.get(1));
                    relay.additional = moderator.sign(second).await().toMap();
                    assertTrue("each selected rule approved", perRule.apply(bid).await());
                    second.withTag("l", "uncertain", selected.get(1));
                    relay.additional = moderator.sign(second).await().toMap();
                    assertFalse("ambiguous rule approved", perRule.apply(bid).await());
                } finally {
                    AdNetwork.closeRelayPool(pool);
                }
            }
        } finally {
            if (previous == null) System.clearProperty(property); else System.setProperty(property, previous);
        }
    }

    private static SignedNostrEvent label(NostrKeyPairSigner signer, String target, String verdict, Instant at)
        throws Exception {
        return signer
            .sign(
                new UnsignedNostrEvent()
                    .withKind(1985)
                    .createdAt(at)
                    .withTag("e", target, "wss://relay.example")
                    .withTag("L", "example.rating")
                    .withTag("l", verdict, "example.rating")
                    .withTag("expiration", Long.toString(at.getEpochSecond() + 120))
                    .withContent("")
            )
            .await();
    }

    private static final class FakeRelay implements AutoCloseable {

        final ServerSocket server = new ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"));
        final java.util.Set<Socket> sockets = java.util.concurrent.ConcurrentHashMap.newKeySet();
        final Thread thread;
        volatile Map<String, Object> response;
        volatile Map<String, Object> additional;

        FakeRelay(Map<String, Object> response) throws IOException {
            this.response = response;
            thread =
                new Thread(
                    () -> {
                        while (!server.isClosed()) {
                            try {
                                Socket socket = server.accept();
                                sockets.add(socket);
                                Thread handler = new Thread(() -> handle(socket), "moderation-relay-connection");
                                handler.setDaemon(true);
                                handler.start();
                            } catch (IOException closed) {
                                return;
                            }
                        }
                    },
                    "moderation-relay"
                );
            thread.setDaemon(true);
            thread.start();
        }

        int port() {
            return server.getLocalPort();
        }

        private void handle(Socket socket) {
            try (socket) {
                socket.setSoTimeout(30000);
                DataInputStream in = new DataInputStream(socket.getInputStream());
                DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                StringBuilder headers = new StringBuilder();
                while (!headers.toString().endsWith("\r\n\r\n")) {
                    int next = in.read();
                    if (next < 0 || headers.length() > 16384) throw new IOException();
                    headers.append((char) next);
                }
                String key = null;
                for (String line : headers.toString().split("\r\n")) if (
                    line.toLowerCase(java.util.Locale.ROOT).startsWith("sec-websocket-key:")
                ) key = line.substring(line.indexOf(':') + 1).trim();
                if (key == null) throw new IOException();
                String accept = Base64
                    .getEncoder()
                    .encodeToString(
                        MessageDigest
                            .getInstance("SHA-1")
                            .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII))
                    );
                out.write(
                    (
                        "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " +
                        accept +
                        "\r\n\r\n"
                    ).getBytes(StandardCharsets.US_ASCII)
                );
                out.flush();
                while (!server.isClosed()) {
                    String text = readText(in);
                    if (text == null) break;
                    if (text.isEmpty()) continue;
                    List<?> message = NGEPlatform.get().fromJSON(text, List.class);
                    if ("REQ".equals(message.get(0))) {
                        String sub = message.get(1).toString();
                        send(out, NGEPlatform.get().toJSON(List.of("EVENT", sub, response)));
                        if (additional != null) send(out, NGEPlatform.get().toJSON(List.of("EVENT", sub, additional)));
                        send(out, NGEPlatform.get().toJSON(List.of("EOSE", sub)));
                    }
                }
            } catch (Exception ignored) {} finally {
                sockets.remove(socket);
            }
        }

        private static String readText(DataInputStream in) throws IOException {
            int first = in.read();
            if (first < 0 || (first & 15) == 8) return null;
            int second = in.readUnsignedByte();
            long length = second & 127;
            if (length == 126) length = in.readUnsignedShort(); else if (length == 127) length = in.readLong();
            if (length < 0 || length > 1048576) throw new IOException();
            byte[] mask = (second & 128) != 0 ? in.readNBytes(4) : null;
            byte[] data = in.readNBytes((int) length);
            if (data.length != length) throw new EOFException();
            if (mask != null) for (int i = 0; i < data.length; i++) data[i] ^= mask[i % 4];
            return (first & 15) == 1 ? new String(data, StandardCharsets.UTF_8) : "";
        }

        private static void send(DataOutputStream out, String text) throws IOException {
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            out.writeByte(0x81);
            if (bytes.length < 126) out.writeByte(bytes.length); else {
                out.writeByte(126);
                out.writeShort(bytes.length);
            }
            out.write(bytes);
            out.flush();
        }

        @Override
        public void close() throws Exception {
            server.close();
            for (Socket socket : sockets) socket.close();
            thread.join(2000);
        }
    }
}
