/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2026, Nostr Game Engine
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.client.services.display;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.ngengine.nostr4j.keypair.NostrPublicKey;
import org.ngengine.nostrads.client.AdNetwork;
import org.ngengine.nostrads.protocol.AdBidEvent;
import org.ngengine.nostrads.protocol.types.AdMimeType;

/**
 * Exact HTTPS origins a display client trusts for creative downloads.
 * No DNS lookups or network requests are needed to select a bid.
 */
public final class ImageOrigins {

    private static final String BAND = "https://blossom.band";
    private static final String BUILD = "https://image.nostr.build";
    private static final String BLOSSOM_24242 = "https://24242.io";
    private static final String CDN_24242 = "https://c.24242.io";
    private static final Pattern BLOB = Pattern.compile("/[a-fA-F0-9]{64}(?:\\.[a-zA-Z0-9]+)?");

    public static final List<String> DEFAULTS;

    static {
        List<String> origins = new ArrayList<>(AdNetwork.DEFAULT_BLOSSOM_SERVERS);
        origins.add(BUILD);
        origins.add(CDN_24242);
        origins.add("https://cdn.azzamo.media");
        DEFAULTS = List.copyOf(origins);
    }

    private final Set<String> allowed = new LinkedHashSet<>();

    public ImageOrigins(Collection<String> origins) {
        for (String value : origins) {
            URI uri = URI.create(value);
            String origin = origin(uri);
            if (
                origin == null ||
                (!uri.getRawPath().isEmpty() && !"/".equals(uri.getRawPath())) ||
                uri.getRawQuery() != null ||
                uri.getRawFragment() != null
            ) {
                throw new IllegalArgumentException("Expected an HTTPS image origin without a path, query or fragment");
            }
            allowed.add(origin);
        }
    }

    public List<String> origins() {
        return List.copyOf(allowed);
    }

    private static String origin(URI uri) {
        int port = uri.getPort();
        if (
            !"https".equalsIgnoreCase(uri.getScheme()) ||
            uri.getHost() == null ||
            uri.getRawUserInfo() != null ||
            port == 0 ||
            port > 65535 ||
            uri.getRawAuthority().endsWith(":")
        ) return null;
        return "https://" + uri.getHost().toLowerCase(Locale.ROOT) + (port == -1 || port == 443 ? "" : ":" + port);
    }

    boolean accepts(AdBidEvent bid) {
        return bid.getMIMEType() == AdMimeType.TEXT_PLAIN || imageUrl(bid) != null;
    }

    /**
     * Returns the approved download URL, or null for text and unsupported images.
     * Fetch this URL with redirects disabled. The signed payload is never modified.
     */
    public String imageUrl(AdBidEvent bid) {
        if (bid.getMIMEType() == AdMimeType.TEXT_PLAIN) return null;
        return imageUrl(bid.getPayload(), bid.getPubkey());
    }

    /**
     * Resolves the same image policy for an advertiser preview before signing.
     */
    public String imageUrl(String payload, NostrPublicKey advertiser) {
        URI uri;
        try {
            uri = URI.create(payload);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
        String source = origin(uri);
        if (source == null) return null;
        boolean listed = allowed.contains(source);

        // 24242 shards by the first six digest characters. Build the exact CDN
        // path without following the upload server's redirect or forwarding its query.
        String path = uri.getRawPath();
        if (listed && source.equals(BLOSSOM_24242) && allowed.contains(CDN_24242) && BLOB.matcher(path).matches()) {
            return CDN_24242 + "/" + path.substring(1, 4) + "/" + path.substring(4, 7) + path;
        }

        // Blossom Band redirects these blobs to nostr.build. Derive the CDN path locally
        // from the digest, so an untrusted redirect can never choose the next host.
        if (
            allowed.contains(BUILD) &&
            (source.equals(BAND) || source.endsWith(".blossom.band")) &&
            BLOB.matcher(uri.getRawPath()).matches() &&
            (listed || (allowed.contains(BAND) && source.equals("https://" + advertiser.asBech32() + ".blossom.band")))
        ) {
            return BUILD + "/resp/orig" + uri.getRawPath();
        }
        return listed ? payload : null;
    }
}
