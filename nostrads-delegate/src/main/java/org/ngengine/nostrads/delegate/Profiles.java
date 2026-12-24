/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.delegate;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.ngengine.lnurl.LnUrl;
import org.ngengine.nostr4j.*;
import org.ngengine.nostr4j.event.SignedNostrEvent;
import org.ngengine.nostr4j.nip01.Nip01UserMetadata;
import org.ngengine.nostr4j.store.*;
import org.ngengine.nostrads.security.VerifiedNostrPool;

public final class Profiles implements AutoCloseable {

    private final NostrEventCache cache;
    private final VerifiedNostrPool reader = new VerifiedNostrPool();
    private final LookupCache<SignedNostrEvent> profiles;
    private final List<String> relays;
    private final Map<List<String>, NostrSubscription> watchers = new HashMap<>();
    private Instant since = Instant.now().minusSeconds(1);
    private final ExecutorService reads = Executors.newVirtualThreadPerTaskExecutor();

    public Profiles(Settings settings, List<String> relays) throws Exception {
        profiles = new LookupCache<>(settings.profiles(), settings.profileTtl());
        this.relays = relays;
        cache = new NostrEventCache(new NostrInMemoryEventStore(settings.profiles()));
        cache.setReplaceableTtl(Duration.ofSeconds(settings.profileTtl())).await();
        reader.connectRelay(new NostrCacheRelay(cache)).await();
        for (String url : relays) reader.connectRelay(new NostrRelay(url));
    }

    private static final Comparator<SignedNostrEvent> NEWEST = Comparator
        .comparing(SignedNostrEvent::getCreatedAt)
        .reversed()
        .thenComparing(SignedNostrEvent::getId);

    public SignedNostrEvent get(String author) throws Exception {
        return profiles.get(author, () -> lookup(author, false));
    }

    // Only the delegate may fall back to its own template when one of the relays is offline.
    public SignedNostrEvent getForAnnouncement(String author) throws Exception {
        return lookup(author, true);
    }

    private SignedNostrEvent lookup(String author, boolean own) throws Exception {
        NostrFilter filter = new NostrFilter().withKind(0).withAuthor(author);
        List<SignedNostrEvent> found = new ArrayList<>(cache.query(List.of(filter)).await());
        List<Future<List<SignedNostrEvent>>> requests = new ArrayList<>();
        for (String relay : relays) requests.add(reads.submit(() -> Network.page(reader, relay, filter, 2, 3)));
        int complete = 0;
        for (Future<List<SignedNostrEvent>> request : requests) {
            try {
                found.addAll(request.get());
                complete++;
            } catch (ExecutionException e) {
                /* Try the remaining relays. */
            }
        }
        if (complete == 0) throw new TimeoutException("No profile relay available");
        SignedNostrEvent latest = found
            .stream()
            .filter(e -> filter.matches(e) && !e.getCreatedAt().isAfter(Instant.now()))
            .min(NEWEST)
            .orElse(null);
        if (latest != null) {
            if (!latest.verify()) throw new IllegalArgumentException("Invalid profile");
            cache.put(latest).await();
        } else if (!own && complete != relays.size()) throw new TimeoutException("Incomplete profile lookup");
        return latest;
    }

    /** Follow only cached authors and avoid a relay-wide kind-0 subscription. */
    public synchronized void follow(java.util.function.Consumer<String> invalidate) {
        List<String> keys = profiles.keys();
        Collections.sort(keys);
        Set<List<String>> batches = new HashSet<>();
        for (int i = 0; i < keys.size(); i += 256) batches.add(List.copyOf(keys.subList(i, Math.min(keys.size(), i + 256))));
        watchers
            .entrySet()
            .removeIf(entry -> {
                if (batches.contains(entry.getKey())) return false;
                entry.getValue().close();
                return true;
            });
        Instant now = Instant.now();
        for (List<String> batch : batches) watchers.computeIfAbsent(
            batch,
            authors -> {
                NostrFilter filter = new NostrFilter().withKind(0).since(since);
                for (String author : authors) filter.withAuthor(author);
                NostrSubscription subscription = reader.subscribe(filter, relays);
                subscription.addEventListener((sub, event, stored) -> {
                    if (!filter.matches(event) || event.getCreatedAt().isAfter(Instant.now())) return;
                    String author = event.getPubkey().asHex();
                    SignedNostrEvent old = profiles.peek(author);
                    if (old != null && NEWEST.compare(event, old) >= 0) return;
                    profiles.invalidate(author);
                    cache.put(event);
                    if (old != null) try {
                        LnUrl url = new Nip01UserMetadata(old).getPaymentAddress();
                        if (url != null) invalidate.accept(url.toBech32());
                    } catch (java.net.URISyntaxException invalid) {
                        // An unusable address has no cached LNURL parameters.
                    }
                });
                subscription.open();
                return subscription;
            }
        );
        since = now.minusSeconds(2);
    }

    public String destination(String author) throws Exception {
        SignedNostrEvent event = Objects.requireNonNull(get(author), "Missing profile");
        LnUrl url = Objects.requireNonNull(new Nip01UserMetadata(event).getPaymentAddress(), "Missing destination");
        if (
            !"https".equalsIgnoreCase(url.toURI().getScheme()) ||
            url.toURI().getHost() == null ||
            url.toURI().getUserInfo() != null
        ) throw new IllegalArgumentException("Invalid destination");
        return url.toBech32();
    }

    public String statistics() {
        return "profilesHitMissJoinedEvicted=" + profiles;
    }

    public void close() {
        reads.shutdownNow();
        reader.close();
    }
}
