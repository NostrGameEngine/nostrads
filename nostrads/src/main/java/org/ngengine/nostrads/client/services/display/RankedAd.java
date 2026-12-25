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

import java.time.Instant;
import java.util.List;
import org.ngengine.nostrads.protocol.AdBidEvent;
import org.ngengine.nostrads.protocol.types.AdSize;
import org.ngengine.nostrads.protocol.types.AdTaxonomy;

public final class RankedAd {

    private static final java.util.logging.Logger logger = java.util.logging.Logger.getLogger(RankedAd.class.getName());
    private final AdBidEvent bid;
    private volatile long retryAfter;

    RankedAd(AdBidEvent bid) {
        this.bid = bid;
    }

    void recordError() {
        retryAfter = Instant.now().getEpochSecond() + 60;
    }

    private double aspectRatioRatio(double aspect1, double aspect2) {
        // Ensure the ratio is >= 1 by dividing the larger by the smaller
        if (aspect1 > aspect2) {
            return aspect1 / aspect2;
        } else {
            return aspect2 / aspect1;
        }
    }

    public AdBidEvent get() {
        return bid;
    }

    /**
     * Get the base score for global ranking
     *
     * @return the base score for this bid
     */
    protected double getBaseScore() {
        if (Instant.now().getEpochSecond() < retryAfter) return 0;
        return Math.log(1.0 + Math.min(1000000L, bid.getBidMsats()));
    }

    public double getContextualScore(Adspace space, int width, int height) {
        AdSize size = bid.getDimensions();
        if (size == null) return -1; // Invalid size
        // 0) Compute scaling on each axis (±20% allowed)
        int bidW = size.getWidth();
        int bidH = size.getHeight();
        double scaleX = (double) width / bidW;
        double scaleY = (double) height / bidH;

        final double MIN_SCALE = 0.8; // allow up to 20% shrink
        final double MAX_SCALE = 1.2; // allow up to 20% enlarge
        if (scaleX < MIN_SCALE || scaleY < MIN_SCALE || scaleX > MAX_SCALE || scaleY > MAX_SCALE) {
            logger.fine(String.format("Bid %s scale out of bounds (%.2fx, %.2fx)", bid.getId(), scaleX, scaleY));
            return -1;
        }

        // 1) Aspect–ratio compatibility
        double spaceAR = space.getRatio().getFloatValue();
        double bidAR = bid.getAspectRatio().getFloatValue();
        double arRatio = aspectRatioRatio(spaceAR, bidAR);
        if (arRatio > 2.0) {
            return -1;
        }
        double aspectDiff = Math.abs(spaceAR - bidAR);
        double aspectScore = 0.7 + 0.3 * Math.exp(-aspectDiff * 2.0);

        // 2) Category boost
        double categoryScore = 1.0;
        List<AdTaxonomy.Term> cats = space.getCategories();
        if (cats != null && !cats.isEmpty()) {
            boolean match = bid.matchesAnyCategory(cats);
            categoryScore = match ? 1.2 : 1.0;
        }

        // 3) Geometric-mean size score (rewards closer fit)
        double sizeScore = Math.sqrt(
            Math.min(width, bidW) / (double) Math.max(width, bidW) * Math.min(height, bidH) / (double) Math.max(height, bidH)
        );

        // 4) Combine with global base score
        return getBaseScore() * aspectScore * categoryScore * sizeScore;
    }
}
