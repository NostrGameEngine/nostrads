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

package org.ngengine.nostrads.client.services;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.ngengine.nostrads.protocol.AdBidEvent;
import org.ngengine.nostrads.protocol.BidPerformance;
import org.ngengine.platform.AsyncTask;
import org.ngengine.platform.NGEPlatform;
import org.ngengine.platform.VStore;

/**
 * Local ranking history. A delegate's availability and an advertiser's payment history
 * have independent clocks, even when both roles use the same public key.
 */
public class PenaltyStorage {

    private static final Logger logger = Logger.getLogger(PenaltyStorage.class.getName());
    private static final String PATH = "nostrads/ranking.json";
    private static final int CAPACITY = 2048;
    private static final long RECOVERY_SECONDS = 300;
    private static final int PAUSE_AT = 6;
    private static final long WORK_CACHE_SECONDS = 300;
    private final Map<String, Long> history = new LinkedHashMap<>();
    private AsyncTask<Void> lastWrite = AsyncTask.completed(null);
    private final Map<String, Long> work = new LinkedHashMap<>();
    private final Map<String, BidPerformance> estimates = new LinkedHashMap<>();
    private final Map<String, DelegateForecast> forecasts = new LinkedHashMap<>();
    private final Map<String, DelegateReliability> delegates = new LinkedHashMap<>();
    public static final double DEFAULT_REFERENCE = 0.1;
    private final VStore store;
    private final LongSupplier clock;
    private final Supplier<AsyncTask<Runnable>> acquireLock;
    private long revision;
    private volatile boolean memoryOnly;
    private final AsyncTask<Void> initialRead;

    public PenaltyStorage(VStore store) {
        this(store, () -> Instant.now().getEpochSecond());
    }

    public PenaltyStorage(VStore store, LongSupplier clock) {
        this(store, clock, null);
    }

    /**
     * Shared stores supply an exclusive lock whose result releases it. Browser workers
     * use this to serialize the whole read/update/write cycle across tabs.
     */
    public PenaltyStorage(VStore store, LongSupplier clock, Supplier<AsyncTask<Runnable>> acquireLock) {
        this.store = store;
        this.clock = clock;
        this.acquireLock = acquireLock;
        if (store != null) lastWrite = recover(refresh());
        initialRead = lastWrite;
    }

    private AsyncTask<byte[]> read() {
        return store.exists(PATH).compose(exists -> exists ? store.readFully(PATH) : AsyncTask.<byte[]>completed(null));
    }

    private void restore(byte[] bytes) {
        if (bytes == null) return;
        Map<?, ?> saved;
        try {
            saved = NGEPlatform.get().fromJSON(new String(bytes, StandardCharsets.UTF_8), Map.class);
        } catch (RuntimeException malformed) {
            logger.log(Level.WARNING, "Ignoring invalid ranking cache", malformed);
            return;
        }
        if (saved == null) return;
        long now = clock.getAsLong();
        Object pending = saved.get("forecasts");
        if (pending instanceof Map) {
            for (Map.Entry<?, ?> row : ((Map<?, ?>) pending).entrySet()) {
                if (!(row.getKey() instanceof String) || !(row.getValue() instanceof Map)) continue;
                DelegateForecast forecast = DelegateForecast.restore((Map<?, ?>) row.getValue(), now);
                if (forecast != null) forecasts.put((String) row.getKey(), forecast);
                trim(forecasts);
            }
        }
        Object records = saved.get("delegates");
        if (records instanceof Map) {
            for (Map.Entry<?, ?> row : ((Map<?, ?>) records).entrySet()) {
                if (!(row.getKey() instanceof String) || !(row.getValue() instanceof Map)) continue;
                DelegateReliability data = DelegateReliability.restore((Map<?, ?>) row.getValue(), now);
                if (data != null) delegates.putIfAbsent((String) row.getKey(), data);
                trim(delegates);
            }
        }
        for (Map.Entry<?, ?> entry : saved.entrySet()) {
            if (!(entry.getKey() instanceof String) || !(entry.getValue() instanceof Number)) continue;
            long until = ((Number) entry.getValue()).longValue();
            if (until > now && until <= now + 10 * RECOVERY_SECONDS) {
                history.putIfAbsent((String) entry.getKey(), until);
                trim(history);
            }
        }
    }

    /** Manual negotiations only need the initial read, even when a selection queued a write. */
    public synchronized AsyncTask<Void> initialized() {
        return initialRead;
    }

    /** Refresh before selection. An older asynchronous read must never undo a local observation. */
    public synchronized AsyncTask<Void> ready() {
        if (store == null || acquireLock == null || memoryOnly) return lastWrite;
        lastWrite = lastWrite.compose(ignored -> recover(refresh()));
        return lastWrite;
    }

    private synchronized AsyncTask<Void> refresh() {
        long version = revision;
        return read()
            .then(bytes -> {
                synchronized (this) {
                    if (memoryOnly || version != revision) return null;
                    history.clear();
                    delegates.clear();
                    forecasts.clear();
                    restore(bytes);
                }
                return null;
            });
    }

    private AsyncTask<Void> recover(AsyncTask<Void> operation) {
        return NGEPlatform
            .get()
            .wrapPromise((resolve, reject) ->
                operation
                    .then(done -> {
                        resolve.accept(null);
                        return null;
                    })
                    .catchException(error -> {
                        memoryOnly = true;
                        logger.log(Level.WARNING, "Keeping ranking history in memory for this session", error);
                        resolve.accept(null);
                    })
            );
    }

    private static void trim(Map<String, ?> entries) {
        while (entries.size() > CAPACITY) entries.remove(entries.keySet().iterator().next());
    }

    private void increase(String key, long now, long seconds) {
        long until = history.getOrDefault(key, now);
        history.remove(key);
        history.put(key, Math.min(now + 10 * RECOVERY_SECONDS, Math.max(until, now) + seconds));
        trim(history);
    }

    private byte[] snapshot(long now) {
        history.values().removeIf(until -> until <= now);
        Map<String, Object> state = new HashMap<>(history);
        Map<String, Object> records = new HashMap<>();
        delegates.values().removeIf(data -> data.expired(now));
        delegates.forEach((key, data) -> records.put(key, data.snapshot()));
        state.put("delegates", records);
        Map<String, Object> pending = new HashMap<>();
        forecasts.values().removeIf(forecast -> forecast.expired(now));
        forecasts.forEach((key, forecast) -> pending.put(key, forecast.snapshot()));
        state.put("forecasts", pending);
        return NGEPlatform.get().toJSON(state).getBytes(StandardCharsets.UTF_8);
    }

    private void change(Consumer<PenaltyStorage> mutation) {
        mutation.accept(this);
        if (store == null || memoryOnly) return;
        revision++;
        if (acquireLock == null) {
            byte[] bytes = snapshot(clock.getAsLong());
            lastWrite = lastWrite.compose(ignored -> recover(store.writeFully(PATH, bytes)));
        } else {
            lastWrite = lastWrite.compose(ignored -> recover(acquireLock.get().compose(release -> persist(mutation, release))));
        }
    }

    /** Apply just this observation to the latest shared state, never a stale tab snapshot. */
    private AsyncTask<Void> persist(Consumer<PenaltyStorage> mutation, Runnable release) {
        AsyncTask<Boolean> commit = AsyncTask
            .<Void>completed(null)
            .compose(start -> read())
            .compose(bytes -> {
                PenaltyStorage shared = new PenaltyStorage(null, clock);
                shared.restore(bytes);
                mutation.accept(shared);
                return store.writeFully(PATH, shared.snapshot(clock.getAsLong()));
            })
            // IndexedDB-backed VStore defers close. This read waits for its commit.
            .compose(saved -> store.exists(PATH));

        return NGEPlatform
            .get()
            .wrapPromise((resolve, reject) ->
                commit
                    .then(saved -> {
                        release.run();
                        resolve.accept(null);
                        return null;
                    })
                    .catchException(error -> {
                        release.run();
                        reject.accept(error);
                    })
            );
    }

    /** Rotation is deliberately capped. A burst of pending conversions cannot suspend an identity. */
    public synchronized void interacted(AdBidEvent bid) {
        long now = clock.getAsLong();
        String creative = bid.getCoordinates().coords();
        String advertiser = bid.getPubkey().asHex();
        String delegate = bid.getDelegate().asHex();
        change(state -> {
            state.history.merge("rotation:bid:" + creative, now + 300, Math::max);
            state.history.merge("rotation:advertiser:" + advertiser, now + 120, Math::max);
            state.history.merge("rotation:delegate:" + delegate, now + 30, Math::max);
            trim(state.history);
        });
    }

    /** A silent reservation only affects the delegate. A signed refusal after interaction affects the bid most. */
    public synchronized void failed(AdBidEvent bid, boolean refused) {
        long now = clock.getAsLong();
        String delegate = bid.getDelegate().asHex();
        String creative = bid.getCoordinates().coords();
        String advertiser = bid.getPubkey().asHex();
        change(state -> {
            state.increase("delegate:" + delegate, now, refused ? 60 : 600);
            if (!refused) state.reliability(delegate).reservation(now, 1);
            if (refused) {
                state.increase("bid:" + creative, now, 900);
                state.increase("advertiser:" + advertiser, now, 600);
            }
        });
    }

    private DelegateReliability reliability(String delegate) {
        DelegateReliability data = delegates.computeIfAbsent(delegate, ignored -> new DelegateReliability());
        trim(delegates);
        return data;
    }

    /** Count a valid reservation once, even if the viewer later switches to a cheaper delegate. */
    public synchronized void accepted(AdBidEvent bid) {
        long now = clock.getAsLong();
        String delegate = bid.getDelegate().asHex();
        change(state -> state.reliability(delegate).reservation(now, 0));
    }

    public void observe(String delegate, BidPerformance report) {
        observeAll(Map.of(delegate, List.of(report)));
    }

    /** Cache validated reports in memory. Only advertiser forecasts are needed across sessions. */
    public synchronized void observeAll(Map<String, List<BidPerformance>> reports) {
        long now = clock.getAsLong();
        Map<String, BidPerformance> updates = new LinkedHashMap<>();
        for (Map.Entry<String, List<BidPerformance>> row : reports.entrySet()) {
            for (BidPerformance report : row.getValue()) {
                String key = row.getKey() + ":" + report.target();
                if (!report.current(now) || !report.supersedes(estimates.get(key))) continue;
                estimates.remove(key);
                estimates.put(key, report);
                trim(estimates);
                if (!report.target().startsWith("30100:")) updates.put(key, report);
            }
        }
        if (!updates.isEmpty()) change(state -> updates.forEach((key, report) -> state.record(key, report, now)));
    }

    private void record(String key, BidPerformance report, long now) {
        DelegateForecast previous = forecasts.get(key);
        if (previous != null) {
            if (previous.created >= report.created()) return;
            if (previous.canCompare(report)) {
                String delegate = key.substring(0, key.indexOf(':'));
                reliability(delegate).compare(now, previous, report);
            }
        }
        forecasts.remove(key);
        forecasts.put(key, new DelegateForecast(report, now));
        trim(forecasts);
    }

    private static double median(List<Double> values) {
        Collections.sort(values);
        int middle = values.size() / 2;
        return (values.get(middle) + values.get((values.size() - 1) / 2)) / 2;
    }

    /** One vote per delegate. Sparse markets and expired estimates fall back to a fixed prior. */
    public synchronized double reference(List<AdBidEvent> bids, long floor) {
        long now = clock.getAsLong();
        Map<String, List<Double>> groups = new HashMap<>();
        for (AdBidEvent bid : bids) {
            String issuer = bid.getDelegate().asHex();
            BidPerformance report = estimates.get(issuer + ":" + bid.getCoordinates().coords());
            if (report == null || !report.current(now) || report.sample() < 50 || bid.isExpired()) continue;
            if (remaining("delegate:" + issuer, now, RECOVERY_SECONDS) > PAUSE_AT - 1) continue;
            groups
                .computeIfAbsent(issuer, ignored -> new ArrayList<>())
                .add(report.yieldRatio(bid.getBidMsats() / (double) floor));
        }
        if (groups.size() < 3) return DEFAULT_REFERENCE;
        List<Double> medians = new ArrayList<>();
        for (List<Double> group : groups.values()) medians.add(median(group));
        double market = Math.min(0.5, Math.max(0.02, median(medians)));
        return (3 * DEFAULT_REFERENCE + medians.size() * market) / (3 + medians.size());
    }

    public synchronized void declined(AdBidEvent bid) {
        long now = clock.getAsLong();
        String delegate = bid.getDelegate().asHex();
        String id = bid.getId();
        change(state -> {
            state.reliability(delegate).reservation(now, 0.25);
            state.history.merge("declined:" + id, now + 60, Math::max);
            trim(state.history);
        });
    }

    /** A work quote is a short-lived cost estimate, never a missed payment. */
    public synchronized boolean rememberWork(AdBidEvent bid, int difficulty) {
        String delegate = "delegate:" + bid.getDelegate().asHex();
        String advertiser = "advertiser:" + bid.getPubkey().asHex();
        long now = clock.getAsLong();
        boolean fresh = work.getOrDefault(delegate, 0L) <= now;
        if (difficulty > 0) {
            long until = now + WORK_CACHE_SECONDS;
            work.put(delegate, until);
            work.put(advertiser, until);
            trim(work);
        } else {
            work.remove(delegate);
        }
        return difficulty > 0 && fresh;
    }

    public synchronized boolean requiresWork(AdBidEvent bid) {
        return work.getOrDefault("delegate:" + bid.getDelegate().asHex(), 0L) > clock.getAsLong();
    }

    private double remaining(String key, long now, long seconds) {
        return Math.max(0, history.getOrDefault(key, now) - now) / (double) seconds;
    }

    /** Re-evaluate on every ranking pass so a paused party recovers without receiving another offer. */
    public double weight(AdBidEvent bid) {
        return weight(bid, bid.getPriceSlot().getValueMsats());
    }

    public double weight(AdBidEvent bid, long slotFloor) {
        return weight(bid, slotFloor, DEFAULT_REFERENCE);
    }

    /** Allow an alternative only when it has a recent forecast and a responsive delegate. */
    public synchronized boolean canRotateTo(AdBidEvent bid) {
        long now = clock.getAsLong();
        String key = bid.getDelegate().asHex();
        BidPerformance report = estimates.get(key + ":" + bid.getCoordinates().coords());
        DelegateReliability data = delegates.get(key);
        return (
            report != null &&
            report.current(now) &&
            report.score() > 0 &&
            remaining("delegate:" + key, now, RECOVERY_SECONDS) == 0 &&
            (data == null || data.factor(now) >= 0.85)
        );
    }

    public synchronized double weight(AdBidEvent bid, long slotFloor, double reference) {
        long now = clock.getAsLong();
        String advertiser = "advertiser:" + bid.getPubkey().asHex();
        String delegate = "delegate:" + bid.getDelegate().asHex();
        String creative = "bid:" + bid.getCoordinates().coords();
        double a = remaining(advertiser, now, RECOVERY_SECONDS);
        double d = remaining(delegate, now, RECOVERY_SECONDS);
        double b = remaining(creative, now, RECOVERY_SECONDS);
        if (a > PAUSE_AT - 1 || d > PAUSE_AT - 1 || b > PAUSE_AT - 1) return 0;
        double rotation =
            remaining("rotation:" + creative, now, 300) +
            0.3 *
            remaining("rotation:" + advertiser, now, 120) +
            0.05 *
            remaining("rotation:" + delegate, now, 30);
        double cost = work.getOrDefault(delegate, 0L) > now ? 0.4 : 1;
        if (work.getOrDefault(advertiser, 0L) > now) cost *= 0.9;
        if (history.getOrDefault("declined:" + bid.getId(), 0L) > now) return 0;
        String signer = bid.getDelegate().asHex() + ":";
        BidPerformance byCreative = estimates.get(signer + bid.getCoordinates().coords());
        BidPerformance byAuthor = estimates.get(signer + bid.getPubkey().asHex());
        double c = byCreative == null ? 0 : byCreative.evidence(now, bid.getBidMsats() / (double) slotFloor, reference);
        double p = byAuthor == null ? 0 : byAuthor.evidence(now, 1, DEFAULT_REFERENCE);
        // A variable market reference must never turn a small positive yield into a hard cutoff.
        if (exhausted(byCreative, now) || (exhausted(byAuthor, now) && c <= 0)) return 0;
        double change = 0.8 * (0.7 * c + 0.3 * p);
        DelegateReliability data = delegates.get(bid.getDelegate().asHex());
        double trust = data == null ? 1 : data.factor(now);
        double performance = 1 + (change > 0 ? 0.5 * change * trust / (1 + d) : change);
        return cost * performance * trust / (1 + a + d + b + rotation);
    }

    private static boolean exhausted(BidPerformance report, long now) {
        return (
            report != null && report.current(now) && report.sample() >= BidPerformance.EXCLUSION_SAMPLE && report.score() == 0
        );
    }
}
