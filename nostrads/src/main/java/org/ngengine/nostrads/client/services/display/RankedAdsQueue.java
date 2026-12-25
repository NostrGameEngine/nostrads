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

package org.ngengine.nostrads.client.services.display;

import jakarta.annotation.Nonnull;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.ngengine.nostr4j.NostrFilter;
import org.ngengine.nostr4j.NostrPool;
import org.ngengine.nostr4j.event.SignedNostrEvent;
import org.ngengine.nostr4j.keypair.NostrPublicKey;
import org.ngengine.nostr4j.pool.fetchpolicy.NostrPoolFetchPolicy;
import org.ngengine.nostr4j.pool.fetchpolicy.NostrWaitForEventFetchPolicy;
import org.ngengine.nostrads.client.services.PenaltyStorage;
import org.ngengine.nostrads.protocol.AdBidEvent;
import org.ngengine.nostrads.protocol.BidPerformance;
import org.ngengine.nostrads.protocol.types.AdTaxonomy;
import org.ngengine.platform.AsyncTask;
import org.ngengine.platform.NGEPlatform;

public class RankedAdsQueue {

    private static final Logger logger = Logger.getLogger(AdsDisplayClient.class.getName());
    private static final int numBidsToLoad = 10;
    private static final Duration updateInterval = Duration.ofSeconds(60);

    private final List<RankedAd> rankedBids;
    private final PenaltyStorage penaltyStorage;
    private final NostrPool pool;
    private final AdTaxonomy taxonomy;
    private final Map<String, RankedAd> bidsCache;
    private final Adspace adspace;
    private final ImageOrigins imageOrigins;
    final AtomicInteger refs = new AtomicInteger(1);

    private static final int STREAK_LIMIT = 4;
    private NostrPublicKey lastDelegate;
    private int streak;

    private Instant newestBidTime = null;
    private Instant oldestBidTime = null;
    private Instant lastUpdateTime = null;

    public RankedAdsQueue(
        @Nonnull AdTaxonomy taxonomy,
        @Nonnull NostrPool pool,
        @Nonnull PenaltyStorage penaltyStorage,
        @Nonnull Map<String, RankedAd> bidsCache,
        @Nonnull Adspace adspace
    ) {
        this(taxonomy, pool, penaltyStorage, bidsCache, adspace, new ImageOrigins(ImageOrigins.DEFAULTS));
    }

    RankedAdsQueue(
        AdTaxonomy taxonomy,
        NostrPool pool,
        PenaltyStorage penaltyStorage,
        Map<String, RankedAd> bidsCache,
        Adspace adspace,
        ImageOrigins imageOrigins
    ) {
        this.imageOrigins = imageOrigins;
        this.taxonomy = taxonomy;
        this.pool = pool;
        this.penaltyStorage = penaltyStorage;
        this.rankedBids = new LinkedList<>();
        this.bidsCache = bidsCache;
        this.adspace = adspace;
    }

    private boolean isTargetingThisSpace(AdBidEvent bidding) {
        if (adspace.isCategoryRequired() && !bidding.matchesAnyCategory(adspace.getCategories())) return false;
        List<NostrPublicKey> tgs = bidding.getTargetedOfferers();
        // workaround https://github.com/hoytech/strfry/issues/150 with client-side
        // filtering
        if (tgs != null && !tgs.contains(adspace.getUserKey())) {
            logger.finer("Skipping bid not targeted to this offerer: " + bidding.getId());
            return false; // skip bids not targeted to this offerer
        }
        tgs = bidding.getTargetedApps();
        if (tgs != null && !tgs.contains(adspace.getAppKey())) {
            logger.finer("Skipping bid not targeted to this app: " + bidding.getId());
            return false; // skip bids not targeted to this app
        }

        return true;
    }

    private void update() {
        try {
            if (lastUpdateTime != null && Instant.now().isBefore(lastUpdateTime.plus(updateInterval))) {
                return; // skip update if the last update was less than the update interval ago
            }
            lastUpdateTime = Instant.now();

            Instant now = Instant.now();

            List<RankedAd> mergedBids = new ArrayList<>();

            // merge bids with the existing ranked bids and remove expired in the same pass
            synchronized (rankedBids) {
                for (RankedAd r : rankedBids) {
                    AdBidEvent bid = r.get();
                    if (bid.getExpiration() != null && bid.getExpiration().isBefore(now)) {
                        logger.finer("Removing expired bid: " + bid.getId() + " with expiration: " + bid.getExpiration());
                        continue; // skip expired bids
                    }
                    mergeReplaceableBid(mergedBids, r);
                }
            }

            // load a bunch of new bids

            if (newestBidTime == null) {
                newestBidTime = Instant.now();
            }
            if (oldestBidTime == null) {
                oldestBidTime = Instant.now();
            }

            NostrFilter filter = adspace.toFilter();

            int rounds = 0;
            int goodRanks = 0;
            float goodBaseScore = 1.0f;

            // Load bids in rounds, first newer+older, then only older, until we have enough good ranks or we
            // reach the maximum number of rounds
            while (rounds < 3 && goodRanks < numBidsToLoad * 2) {
                logger.finer("Loading bids (round " + rounds + ") using filter: " + filter);
                logger.finer("Newest bid time: " + newestBidTime);
                logger.finer("Oldest bid time: " + oldestBidTime);
                logger.finer("Currently newly loaded bids: " + rankedBids.size());

                AsyncTask<List<RankedAd>> newOlderBids = fetchPage(List.of(filter.clone().until(oldestBidTime)), null);

                List<List<RankedAd>> newBids;
                if (rounds == 0) {
                    AsyncTask<List<RankedAd>> newNewerBids = fetchPage(
                        List.of(filter.clone().since(newestBidTime.minusMillis(2100))),
                        null
                    );
                    newBids = NGEPlatform.get().awaitAll(List.of(newNewerBids, newOlderBids)).await();
                    logger.finer(
                        "Loaded " + newBids.get(0).size() + " newer bids and " + newBids.get(1).size() + " older bids"
                    );
                } else { // rounds > 0 only load from the past (it is unlikely that new bids are added in  this small time frame)
                    newBids = NGEPlatform.get().awaitAll(List.of(newOlderBids)).await();
                    logger.finer("Loaded " + newBids.get(0).size() + " older bids");
                }

                // Advance even when an entire page comes from unsupported image hosts.
                // Nostr's until bound is inclusive and timestamps have second precision.
                for (List<RankedAd> page : newBids) {
                    for (RankedAd r : page) {
                        AdBidEvent bid = r.get();
                        Instant created = bid.getCreatedAt();
                        if (created.isAfter(newestBidTime)) newestBidTime = created;
                        if (!created.isAfter(oldestBidTime)) oldestBidTime = created.minusSeconds(1);

                        try {
                            if (!isTargetingThisSpace(bid)) continue;
                            // Resolve newer revisions before excluding unsupported images, so
                            // a changed creative cannot leave its old version in the queue.
                            mergeReplaceableBid(mergedBids, r);
                            if (!imageOrigins.accepts(bid)) continue;

                            // compute rank quality
                            if (r.getBaseScore() * weight(bid) >= goodBaseScore) {
                                logger.finest("Adding bid: " + bid.getId() + " with score: " + r.getBaseScore());
                                goodRanks++;
                            }
                        } catch (Exception e) {
                            logger.log(Level.WARNING, "Error processing bid: " + bid.getId(), e);
                        }
                    }
                }

                // increase round counter
                rounds++;
            }

            mergedBids.removeIf(ad -> !imageOrigins.accepts(ad.get()));
            refreshPerformance(mergedBids);
            logger.finer("Sort bids by score, total loaded: " + mergedBids.size());
            sort(mergedBids, RankedAd::getBaseScore);

            // remove to fit the number of bids to load
            if (mergedBids.size() > numBidsToLoad) {
                logger.finer("Trimming bids to fit the number of bids to load: " + numBidsToLoad);
                List<RankedAd> kept = new ArrayList<>(mergedBids.subList(0, numBidsToLoad));
                NostrPublicKey first = kept.get(0).get().getDelegate();
                if (kept.stream().allMatch(ad -> first.equals(ad.get().getDelegate()))) {
                    for (int i = numBidsToLoad; i < mergedBids.size(); i++) {
                        RankedAd next = mergedBids.get(i);
                        if (!first.equals(next.get().getDelegate()) && weight(next.get()) > 0) {
                            kept.set(numBidsToLoad - 1, next);
                            break;
                        }
                    }
                }
                mergedBids = kept;
            }

            logger.finer("Total bids loaded: " + mergedBids.size());
            synchronized (rankedBids) {
                this.rankedBids.clear();
                this.rankedBids.addAll(mergedBids);
            }
        } catch (Exception e) {
            logger.log(Level.WARNING, "Error updating ads queue", e);
        }
    }

    private void mergeReplaceableBid(List<RankedAd> bids, RankedAd candidate) {
        String coordinates = candidate.get().getCoordinates().coords();
        for (int i = 0; i < bids.size(); i++) {
            AdBidEvent existing = bids.get(i).get();
            if (!existing.getCoordinates().coords().equals(coordinates)) continue;
            int byTimestamp = candidate.get().getCreatedAt().compareTo(existing.getCreatedAt());
            boolean candidateWins =
                byTimestamp > 0 || (byTimestamp == 0 && candidate.get().getId().compareTo(existing.getId()) < 0);
            if (candidateWins) bids.set(i, candidate);
            return;
        }
        bids.add(candidate);
    }

    private Map<RankedAd, Double> sort(List<RankedAd> bids, java.util.function.ToDoubleFunction<RankedAd> score) {
        // Compute once per candidate. A concurrent timeout must not change comparator ordering mid-sort.
        long floor = adspace.getPriceSlot().getValueMsats();
        List<AdBidEvent> comparable = new ArrayList<>();
        Map<RankedAd, Double> scores = new java.util.HashMap<>();
        for (RankedAd ad : bids) {
            double base = score.applyAsDouble(ad);
            scores.put(ad, base);
            if (base > 0) comparable.add(ad.get());
        }
        double reference = penaltyStorage.reference(comparable, floor);
        for (RankedAd ad : bids) scores.put(ad, scores.get(ad) * penaltyStorage.weight(ad.get(), floor, reference));
        bids.sort((a, b) -> Double.compare(scores.get(b), scores.get(a)));
        return scores;
    }

    private double weight(AdBidEvent bid) {
        return penaltyStorage.weight(bid, adspace.getPriceSlot().getValueMsats());
    }

    /** One subscription with OR filters for address and author labels, before the first reservation. */
    private void refreshPerformance(List<RankedAd> bids) {
        if (bids.isEmpty()) return;
        try {
            java.util.Set<String> delegates = new java.util.LinkedHashSet<>();
            java.util.Set<String> coordinates = new java.util.LinkedHashSet<>();
            java.util.Set<String> authors = new java.util.LinkedHashSet<>();
            java.util.Set<String> requested = new java.util.HashSet<>();
            for (RankedAd ad : bids) {
                AdBidEvent bid = ad.get();
                String delegate = bid.getDelegate().asHex();
                String coordinate = bid.getCoordinates().coords();
                String author = bid.getPubkey().asHex();
                delegates.add(delegate);
                coordinates.add(coordinate);
                authors.add(author);
                requested.add(delegate + ":" + coordinate);
                requested.add(delegate + ":" + author);
            }
            Instant since = Instant.now().minusSeconds(BidPerformance.LIFETIME_SECONDS);
            NostrFilter base = new NostrFilter().withKind(1985).withTag("L", BidPerformance.NAMESPACE).since(since).limit(256);
            for (String delegate : delegates) base.withAuthor(delegate);
            List<NostrFilter> filters = List.of(
                base.clone().withTag("a", coordinates.toArray(new String[0])),
                base.clone().withTag("p", authors.toArray(new String[0]))
            );
            List<SignedNostrEvent> labels = pool
                .fetch(
                    filters,
                    NostrWaitForEventFetchPolicy.get(event -> event.getKind() == 1985, 512, true, Duration.ofMillis(1200))
                )
                .await();
            long now = Instant.now().getEpochSecond();
            Map<String, List<BidPerformance>> reports = new java.util.HashMap<>();
            for (SignedNostrEvent label : labels) {
                BidPerformance report = BidPerformance.parse(label, now);
                if (report == null) continue;
                String delegate = label.getPubkey().asHex();
                if (requested.contains(delegate + ":" + report.target())) {
                    reports.computeIfAbsent(delegate, ignored -> new ArrayList<>()).add(report);
                }
            }
            penaltyStorage.observeAll(reports);
        } catch (Exception unavailable) {
            logger.log(Level.FINE, "No performance update. Keeping unexpired estimates", unavailable);
        }
    }

    /** Count accepted placements, never speculative rankings or refused reservations. */
    synchronized void selected(AdBidEvent bid) {
        NostrPublicKey key = bid.getDelegate();
        streak = key.equals(lastDelegate) ? Math.min(STREAK_LIMIT, streak + 1) : 1;
        lastDelegate = key;
    }

    private synchronized boolean rotate(AdBidEvent bid) {
        return streak >= STREAK_LIMIT && bid.getDelegate().equals(lastDelegate);
    }

    public RankedAd get(int width, int height, Predicate<AdBidEvent> filter) {
        return get(width, height, filter, true);
    }

    RankedAd get(int width, int height, Predicate<AdBidEvent> filter, boolean allowRotation) {
        update();
        List<RankedAd> snapshot;
        synchronized (rankedBids) {
            snapshot = new ArrayList<>(rankedBids);
        }
        Map<RankedAd, Double> scores = sort(snapshot, ad -> ad.getContextualScore(adspace, width, height));
        RankedAd fallback = null;
        RankedAd leader = null;
        for (RankedAd candidate : snapshot) {
            AdBidEvent bid = candidate.get();
            if (bid.isExpired() || scores.get(candidate) <= 0) continue;
            boolean challenged = penaltyStorage.requiresWork(bid);
            if (challenged && fallback != null) continue;
            if (leader != null) {
                if (scores.get(candidate) < 0.3 * scores.get(leader)) break;
                if (
                    challenged || bid.getDelegate().equals(leader.get().getDelegate()) || !penaltyStorage.canRotateTo(bid)
                ) continue;
            }
            try {
                if (filter != null && !filter.test(bid)) continue;
            } catch (Exception error) {
                logger.log(Level.WARNING, "Error applying filter for bid: " + bid.getId(), error);
                candidate.recordError();
                continue;
            }
            if (challenged) {
                fallback = candidate;
                continue;
            }
            if (leader == null && allowRotation && rotate(bid)) {
                leader = candidate;
                continue;
            }
            return candidate;
        }
        return leader != null ? leader : fallback;
    }

    /**
     * Fetch all bids given a list of filters and a fetch policy.
     * @param filters the list of filters to use for fetching bids
     * @param fetchPolicy the fetch policy to use for fetching bids, can be null to use the default
     * @return an AsyncTask that will complete with a list of AdBidEvent
     * @throws IllegalStateException if the AdClient is closing
     *
     */
    public AsyncTask<List<RankedAd>> fetchBids(List<NostrFilter> filters, NostrPoolFetchPolicy fetchPolicy) {
        return fetchPage(filters, fetchPolicy)
            .then(bids -> {
                bids.removeIf(ad -> !imageOrigins.accepts(ad.get()));
                return bids;
            });
    }

    private AsyncTask<List<RankedAd>> fetchPage(List<NostrFilter> filters, NostrPoolFetchPolicy fetchPolicy) {
        // we will use the maximum limit from the filter to autogenerate a fetch policy if one is not provided
        int maxLimit = 0;
        for (NostrFilter filter : filters) {
            if (filter.getLimit() != null && filter.getLimit() > maxLimit) {
                maxLimit = filter.getLimit();
            }
        }

        return pool
            .fetch(
                filters,
                fetchPolicy != null
                    ? fetchPolicy
                    : NostrWaitForEventFetchPolicy.get(
                        e -> true,
                        maxLimit > 0 ? maxLimit : numBidsToLoad,
                        true,
                        Duration.ofSeconds(10)
                    ) // we are going to early stop as soon as we have up to maxLimit events or we receive an eose for every relay
            )
            .then(events -> {
                // turn all the events into bids
                List<RankedAd> bids = new ArrayList<>();
                for (SignedNostrEvent event : events) {
                    try {
                        AdBidEvent bid = new AdBidEvent(taxonomy, event);
                        if (!bid.isValid()) {
                            logger.fine("Invalid bidding event: " + bid.getId());
                            continue; // skip invalid bids
                        }
                        String id = bid.getId();
                        RankedAd rbid;
                        synchronized (bidsCache) {
                            rbid = bidsCache.computeIfAbsent(id, k -> new RankedAd(bid));
                        }
                        bids.add(rbid);
                    } catch (Exception e) {
                        logger.log(Level.WARNING, "Error processing event: " + event.getId(), e);
                    }
                }
                return bids;
            });
    }
}
