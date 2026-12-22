/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2026, Nostr Game Engine
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.client;

import java.util.Collection;
import java.util.List;
import org.ngengine.blossom4j.BlossomAuth;
import org.ngengine.blossom4j.BlossomEndpoint;
import org.ngengine.blossom4j.BlossomPool;
import org.ngengine.nostr4j.NostrPool;
import org.ngengine.nostr4j.NostrRelay;
import org.ngengine.nostr4j.signer.NostrSigner;
import org.ngengine.nostrads.security.VerifiedNostrPool;

/**
 * Public network defaults for NostrAds clients. Each factory creates a new pool
 * owned by the caller. Supplying endpoints replaces the defaults entirely.
 */
public final class AdNetwork {

    public static final List<String> DEFAULT_RELAYS = List.of(
        "wss://relay.ngengine.org",
        "wss://relay2.ngengine.org",
        "wss://relay.primal.net",
        "wss://relay.damus.io",
        "wss://relay.nostr.net",
        "wss://relay.nostr.com",
        "wss://relay.snort.social",
        "wss://nostr.oxtr.dev"
    );

    public static final List<String> DEFAULT_BLOSSOM_SERVERS = List.of(
        "https://blossom.band",
        "https://blossom.azzamo.media",
        "https://24242.io",
        "https://blossom.primal.net",
        "https://blossom.yakihonne.com"
    );

    private AdNetwork() {}

    public static VerifiedNostrPool openRelayPool() {
        return openRelayPool(DEFAULT_RELAYS);
    }

    /**
     * Starts the selected relay connections without waiting for them to open.
     */
    public static VerifiedNostrPool openRelayPool(Collection<String> relays) {
        VerifiedNostrPool pool = new VerifiedNostrPool();
        try {
            for (String relay : relays) {
                pool.addRelay(new NostrRelay(relay));
            }
            return pool;
        } catch (RuntimeException error) {
            closeRelayPool(pool);
            throw error;
        }
    }

    /**
     * Disconnects the dedicated relays created by openRelayPool. Do not use
     * this for relay connections shared with other pools.
     */
    public static void closeRelayPool(NostrPool pool) {
        for (NostrRelay relay : pool.clean()) {
            relay.disconnect("NostrAds client closed");
        }
    }

    public static BlossomPool openBlossomPool(NostrSigner signer) {
        return openBlossomPool(signer, DEFAULT_BLOSSOM_SERVERS);
    }

    /**
     * Configures signed uploads. Delivery CDNs are never upload destinations.
     */
    public static BlossomPool openBlossomPool(NostrSigner signer, Collection<String> servers) {
        BlossomPool pool = new BlossomPool(new BlossomAuth(signer));
        try {
            for (String server : servers) {
                pool.ensureEndpoint(new BlossomEndpoint(server));
            }
            return pool;
        } catch (RuntimeException error) {
            pool.close();
            throw error;
        }
    }
}
