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

package org.ngengine.nostrads.client.services.delegate;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.function.Consumer;
import org.ngengine.nostrads.protocol.negotiation.AdOfferEvent;
import org.ngengine.nostrads.protocol.negotiation.AdPaymentRequestEvent;
import org.ngengine.platform.AsyncExecutor;
import org.ngengine.platform.AsyncTask;
import org.ngengine.platform.NGEPlatform;
import org.ngengine.platform.NGEUtils;
import org.ngengine.platform.VStore;

/**
 * Persists accepted clicks and claims each payment before any invoice or wallet request.
 */
public final class ClickConfirmationStore implements AutoCloseable {

    private static final String PATH = "nostrads/click-confirmations";
    private static final int MAX_ENTRIES = 4096;
    private static final int MAX_BYTES = 16 * 1024 * 1024;
    private final VStore store;
    private final AsyncExecutor callbacks = NGEPlatform.get().newAsyncExecutor();
    private final ArrayBlockingQueue<Boolean> lock = new ArrayBlockingQueue<>(1);
    private final Map<String, Map<String, Object>> entries = new LinkedHashMap<>();
    private final Map<String, Consumer<Void>> waiters = new HashMap<>();

    public ClickConfirmationStore(VStore store) throws Exception {
        this.store = store;
        lock.add(Boolean.TRUE);
        if (store != null && store.exists(PATH).await()) {
            byte[] data = store.readFully(PATH).await();
            if (data.length > MAX_BYTES) throw new IllegalStateException("Click journal is too large");
            Map<String, Object> saved = NGEPlatform.get().fromJSON(new String(data, StandardCharsets.UTF_8), Map.class);
            if (saved == null || saved.size() > MAX_ENTRIES) throw new IllegalStateException("Invalid click journal");
            for (Map.Entry<String, Object> item : saved.entrySet()) {
                if (!item.getKey().matches("[0-9a-f]{64}") || !(item.getValue() instanceof Map<?, ?>)) {
                    throw new IllegalStateException("Invalid saved click");
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> entry = (Map<String, Object>) item.getValue();
                if (
                    !(entry.get("offer") instanceof Map<?, ?>) ||
                    !(entry.get("bid") instanceof String) ||
                    !(entry.get("expires") instanceof Number) ||
                    !(entry.get("status") instanceof String)
                ) {
                    throw new IllegalStateException("Invalid saved click state");
                }
                entries.put(item.getKey(), new HashMap<>(entry));
            }
        }
    }

    public AsyncTask<Boolean> accept(String bidId, AdOfferEvent offer, Instant deadline, boolean confirmationRequired) {
        return accept(bidId, offer, deadline, confirmationRequired, null);
    }

    public AsyncTask<Boolean> accept(
        String bidId,
        AdOfferEvent offer,
        Instant deadline,
        boolean confirmationRequired,
        String payoutAddress
    ) {
        return accept(bidId, offer, deadline, confirmationRequired, payoutAddress, 0);
    }

    public AsyncTask<Boolean> accept(
        String bidId,
        AdOfferEvent offer,
        Instant deadline,
        boolean confirmationRequired,
        String payoutAddress,
        int difficulty
    ) {
        // A penalty lookup can complete on the VStore queue. Return from its callback
        // before waiting for a journal write on that same queue.
        return callbacks.run(() -> recordOffer(bidId, offer, deadline, confirmationRequired, payoutAddress, difficulty));
    }

    private boolean recordOffer(
        String bidId,
        AdOfferEvent offer,
        Instant deadline,
        boolean confirmationRequired,
        String payoutAddress,
        int difficulty
    ) {
        acquire();
        try {
            prune();
            if (entries.containsKey(offer.getId())) return false;
            if (entries.size() >= MAX_ENTRIES) throw new IllegalStateException("Click journal capacity reached");
            Map<String, Object> entry = new HashMap<>();
            entry.put("bid", bidId);
            entry.put("offer", offer.toMap());
            if (payoutAddress != null) entry.put("payout", payoutAddress);
            entry.put("expires", deadline.getEpochSecond());
            entry.put("confirmed", !confirmationRequired);
            entry.put("difficulty", difficulty);
            entry.put("confirmationRequired", confirmationRequired);
            entry.put("status", "waiting");
            entries.put(offer.getId(), entry);
            try {
                commit();
            } catch (RuntimeException error) {
                entries.remove(offer.getId());
                throw error;
            }
            return true;
        } finally {
            lock.add(Boolean.TRUE);
        }
    }

    public AsyncTask<Void> awaitPayment(String bidId, String offerId, AdPaymentRequestEvent request) {
        return awaitPayment(bidId, offerId, request, null);
    }

    public AsyncTask<Void> awaitPayment(String bidId, String offerId, AdPaymentRequestEvent request, Instant deadline) {
        return NGEPlatform
            .get()
            .wrapPromise((resolve, reject) -> {
                Consumer<Void> ready = null;
                Exception failure = null;
                acquire();
                try {
                    Map<String, Object> entry = active(bidId, offerId);
                    if (!"waiting".equals(entry.get("status")) || waiters.containsKey(offerId)) {
                        throw new IllegalStateException("Payment already requested");
                    }
                    if (
                        deadline != null &&
                        !entry.containsKey("request") &&
                        Boolean.TRUE.equals(entry.get("confirmationRequired"))
                    ) {
                        entry.put("expires", deadline.getEpochSecond());
                    }
                    entry.put("request", request.toMap());
                    commit();
                    waiters.put(offerId, resolve);
                    ready = claim(entry, offerId);
                } catch (Exception error) {
                    failure = error;
                } finally {
                    lock.add(Boolean.TRUE);
                }
                if (failure != null) reject.accept(failure); else if (ready != null) signal(ready);
            });
    }

    String revision(String offerId) {
        acquire();
        try {
            Map<String, Object> entry = entries.get(offerId);
            if (entry == null) throw new IllegalArgumentException("Unknown offer");
            return (String) entry.get("bid");
        } finally {
            lock.add(Boolean.TRUE);
        }
    }

    public void requireActive(String bidId, String offerId) {
        acquire();
        try {
            active(bidId, offerId);
        } finally {
            lock.add(Boolean.TRUE);
        }
    }

    public void confirm(String bidId, String offerId) {
        Consumer<Void> ready = null;
        acquire();
        try {
            Map<String, Object> entry = active(bidId, offerId);
            Object previous = entry.put("confirmed", true);
            try {
                commit();
            } catch (RuntimeException error) {
                entry.put("confirmed", previous);
                throw error;
            }
            ready = claim(entry, offerId);
        } finally {
            lock.add(Boolean.TRUE);
        }
        if (ready != null) signal(ready);
    }

    /** The embedded delegate has a bounded journal. The standalone service uses indexed SQLite counters. */
    public int difficulty(String bidId, String viewer) {
        return evaluate(bidId, viewer);
    }

    public boolean coolingDown(String bidId) {
        return evaluate(bidId, null) != 0;
    }

    private int evaluate(String bidId, String viewer) {
        acquire();
        try {
            long now = Instant.now().getEpochSecond();
            long attempts = 0, successes = 0, peers = 0, confirmations = 0;
            Map<String, Integer> distinct = new java.util.HashMap<>();
            long cappedAttempts = 0;
            for (Map<String, Object> entry : entries.values()) {
                if (
                    !bidId.equals(entry.get("bid")) ||
                    !Boolean.TRUE.equals(entry.get("confirmationRequired")) ||
                    !(entry.get("request") instanceof Map)
                ) continue;
                boolean confirmed = Boolean.TRUE.equals(entry.get("confirmed"));
                if (
                    InteractionPolicy.bucket(expires(entry)) >= InteractionPolicy.bucket(now) ||
                    Boolean.TRUE.equals(entry.get("withdrawn"))
                ) continue;
                if (
                    InteractionPolicy.bucket(expires(entry)) < InteractionPolicy.bucket(now) - InteractionPolicy.BUCKETS
                ) continue;
                String author = (String) ((Map<?, ?>) entry.get("offer")).get("pubkey");
                if (author.equals(viewer)) {
                    attempts++;
                    if (confirmed) successes++;
                } else {
                    if (distinct.merge(author, 1, Integer::sum) <= InteractionPolicy.VIEWER_CAP) cappedAttempts++;
                    peers++;
                    if (confirmed) confirmations++;
                }
            }
            if (viewer == null) return InteractionPolicy.coolingDown(cappedAttempts, confirmations) ? 1 : 0;
            return InteractionPolicy.difficulty(attempts, successes, peers, confirmations, distinct.size());
        } finally {
            lock.add(Boolean.TRUE);
        }
    }

    public void finish(String offerId, String status) {
        acquire();
        try {
            Map<String, Object> entry = entries.get(offerId);
            if (entry == null) return;
            if (
                "closed".equals(status) &&
                !Boolean.TRUE.equals(entry.get("confirmed")) &&
                expires(entry) > Instant.now().getEpochSecond()
            ) entry.put("withdrawn", true);
            entry.put("status", status);
            waiters.remove(offerId);
            commit();
        } finally {
            lock.add(Boolean.TRUE);
        }
    }

    public List<Map<String, Object>> recoverable() {
        acquire();
        try {
            List<Map<String, Object>> result = new ArrayList<>();
            for (Map<String, Object> entry : entries.values()) {
                if ("waiting".equals(entry.get("status")) && expires(entry) > Instant.now().getEpochSecond()) {
                    result.add(new HashMap<>(entry));
                }
            }
            return result;
        } finally {
            lock.add(Boolean.TRUE);
        }
    }

    private void signal(Consumer<Void> ready) {
        callbacks.run(() -> {
            ready.accept(null);
            return null;
        });
    }

    @Override
    public void close() {
        callbacks.close();
    }

    private Map<String, Object> active(String bidId, String offerId) {
        Map<String, Object> entry = entries.get(offerId);
        if (
            entry == null ||
            !bidId.equals(entry.get("bid")) ||
            expires(entry) <= Instant.now().getEpochSecond() ||
            "closed".equals(entry.get("status"))
        ) {
            throw new IllegalArgumentException("Unknown or expired click");
        }
        return entry;
    }

    private Consumer<Void> claim(Map<String, Object> entry, String offerId) {
        if (
            !Boolean.TRUE.equals(entry.get("confirmed")) ||
            !"waiting".equals(entry.get("status")) ||
            !waiters.containsKey(offerId)
        ) return null;
        entry.put("status", "processing");
        // A crash after this durable claim must never replay an uncertain wallet payment.
        try {
            commit();
        } catch (RuntimeException error) {
            entry.put("status", "waiting");
            throw error;
        }
        return waiters.remove(offerId);
    }

    private static long expires(Map<String, Object> entry) {
        return NGEUtils.safeLong(entry.get("expires"));
    }

    private void prune() {
        long before = Instant.now().minusSeconds(3600).getEpochSecond();
        entries.entrySet().removeIf(item -> expires(item.getValue()) < before && !waiters.containsKey(item.getKey()));
    }

    private void commit() {
        if (store == null) return;
        byte[] bytes = NGEPlatform.get().toJSON(entries).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) throw new IllegalStateException("Click journal is too large");
        try {
            store.writeFully(PATH, bytes).await();
        } catch (Exception error) {
            throw new IllegalStateException("Could not persist click state", error);
        }
    }

    private void acquire() {
        try {
            lock.take();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while updating click state", error);
        }
    }
}
