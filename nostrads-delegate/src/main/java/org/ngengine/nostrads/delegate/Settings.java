/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.delegate;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.Map;
import org.ngengine.nostrads.protocol.AdProfileMetadata;

/** Administrative quotas and technical limits have intentionally different zero semantics. */
public record Settings(
    Path database,
    int global,
    int advertiser,
    int workers,
    int perViewer,
    int perBid,
    int queued,
    int viewerQueue,
    int waitMs,
    boolean discovery,
    boolean hideWhenFull,
    int profiles,
    int profileTtl,
    boolean metrics,
    int maxWaiting,
    int minBidDifficulty,
    long minimumBytes
) {
    public static long amount(Object value) {
        if (!(value instanceof Number)) throw new IllegalArgumentException("Expected numeric value");
        return new BigDecimal(value.toString()).longValueExact();
    }
    private static int limit(Map<String, Object> config, String name, int fallback, int minimum) {
        int value = Math.toIntExact(amount(config.getOrDefault(name, fallback)));
        if (value < minimum) throw new IllegalArgumentException("Invalid " + name);
        return value;
    }
    private static boolean flag(Map<String, Object> config, String name, boolean fallback) {
        if (config.getOrDefault(name, fallback) instanceof Boolean value) return value;
        throw new IllegalArgumentException("Invalid " + name);
    }
    public static Settings from(Map<String, Object> config) {
        int workers = limit(config, "maxConcurrentNegotiations", 0, 0);
        if (workers == 0) workers = Math.clamp(Runtime.getRuntime().availableProcessors() * 8L, 16, 256);
        int old = limit(config, "maxCampaignsPerAdvertiser", 0, 0);
        int limit = limit(config, "maxCreativesPerAdvertiser", old, 0);
        if (config.containsKey("maxCampaignsPerAdvertiser") && old != limit) throw new IllegalArgumentException(
            "Conflicting advertiser limits"
        );
        Path root = Path.of(System.getenv().getOrDefault("APP_DATA_DIR", System.getProperty("user.home") + "/.nostrads"));
        long bytes = amount(config.getOrDefault("minFreeBytes", 256L * 1024 * 1024));
        if (bytes < 0) throw new IllegalArgumentException("Invalid minFreeBytes");
        int minimum = limit(config, "minBidDifficulty", AdProfileMetadata.DEFAULT_BID_DIFFICULTY, 1);
        if (minimum > AdProfileMetadata.MAX_BID_DIFFICULTY) throw new IllegalArgumentException("Invalid minBidDifficulty");
        return new Settings(
            Path.of((String) config.getOrDefault("databasePath", root.resolve("nostrads.sqlite").toString())),
            limit(config, "maxCreatives", 0, 0),
            limit,
            workers,
            limit(config, "maxConcurrentNegotiationsPerViewer", 4, 1),
            limit(config, "maxConcurrentNegotiationsPerCreative", 0, 0),
            limit(config, "maxQueuedNegotiations", 2048, 1),
            limit(config, "maxQueuedNegotiationsPerViewer", 64, 1),
            limit(config, "maxQueueWaitMs", 2000, 1),
            flag(config, "discoveryEnabled", true),
            flag(config, "hideWhenFull", true),
            limit(config, "profileCacheEntries", 10000, 1),
            limit(config, "profileCacheTtlSeconds", 900, 1),
            flag(config, "metricsEnabled", false),
            limit(config, "maxWaitingOffers", 200000, 1),
            minimum,
            bytes
        );
    }
    public boolean visible(long count) {
        return discovery && (!hideWhenFull || global == 0 || count < global);
    }
}
