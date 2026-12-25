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

package org.ngengine.nostrads.protocol;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.ngengine.nostr4j.event.NostrEvent;
import org.ngengine.nostr4j.event.SignedNostrEvent;
import org.ngengine.nostr4j.event.UnsignedNostrEvent;
import org.ngengine.nostr4j.keypair.NostrPublicKey;
import org.ngengine.nostr4j.signer.NostrSigner;
import org.ngengine.nostrads.protocol.negotiation.AdOfferEvent;
import org.ngengine.nostrads.protocol.types.AdActionType;
import org.ngengine.nostrads.protocol.types.AdAspectRatio;
import org.ngengine.nostrads.protocol.types.AdMimeType;
import org.ngengine.nostrads.protocol.types.AdPriceSlot;
import org.ngengine.nostrads.protocol.types.AdSize;
import org.ngengine.nostrads.protocol.types.AdTaxonomy;
import org.ngengine.platform.AsyncTask;
import org.ngengine.platform.NGEPlatform;
import org.ngengine.platform.NGEUtils;

public class AdBidEvent extends AdEvent {

    /** Require the committed NIP-13 target as well as the actual work on a verified event. */
    public static boolean hasWork(SignedNostrEvent event, int minimum) {
        if (minimum == 0) return true;
        TagValue nonce = event.getFirstTag("nonce");
        if (nonce == null || nonce.size() != 2 || event.getTag("nonce").size() != 1) return false;
        try {
            int target = Integer.parseInt(nonce.get(1));
            return target >= minimum && target <= 256 && event.checkPow(target);
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    public static final int KIND = 30100; // Ad Bid kind
    private static final int MAX_DESCRIPTION_LENGTH = 2048;
    private static final int MAX_TEXT_PAYLOAD_LENGTH = 16 * 1024;
    private static final int MAX_CONTEXT_LENGTH = 4096;
    private static final int MAX_CALL_TO_ACTION_LENGTH = 256;
    private static final int MAX_DELEGATE_PAYLOAD_LENGTH = 16 * 1024;
    private static final int MAX_URL_LENGTH = 2048;
    private static final Duration MAX_HOLD_TIME = Duration.ofDays(1);
    private static final Duration MAX_PAYOUT_RESET_INTERVAL = Duration.ofDays(30);
    private static final Duration MAX_EVENT_LIFETIME = Duration.ofDays(3650);
    private final AdTaxonomy taxonomy;
    private transient AdOfferEvent linkedOffer = null;

    public AdBidEvent(AdTaxonomy taxonomy, SignedNostrEvent event) {
        super(event.toMap(), null);
        this.taxonomy = taxonomy;
    }

    @Override
    public AdBidEvent clone() {
        AdBidEvent event = (AdBidEvent) super.clone();
        event.linkedOffer = null;
        return event;
    }

    public void linkOffer(AdOfferEvent offer) {
        this.linkedOffer = offer;
    }

    public String getDescription() {
        return NGEUtils.safeString(getData("description", true));
    }

    @Nullable
    public String getContext() {
        Object content = getData("context", false);
        return content == null ? null : NGEUtils.safeString(content);
    }

    public String getPayload() {
        return NGEUtils.safeString(getData("payload", true));
    }

    public String getLink() {
        String link = NGEUtils.safeString(getData("link", true));
        if (linkedOffer != null) {
            String separator = link.contains("#") ? (link.endsWith("#") ? "" : "&") : "#";
            link +=
                separator +
                "nostrads-bid-author=" +
                getPubkey().asHex() +
                "&nostrads-bid-d=" +
                encodeIdentifier(getAdId()) +
                "&nostrads-bid-offer=" +
                linkedOffer.getId();
        }
        return link;
    }

    private static String encodeIdentifier(String id) {
        StringBuilder result = new StringBuilder();
        String digits = "0123456789ABCDEF";
        for (byte value : id.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
            int b = value & 255;
            if ((b >= 'a' && b <= 'z') || (b >= 'A' && b <= 'Z') || (b >= '0' && b <= '9') || "-_.~".indexOf(b) >= 0) {
                result.append((char) b);
            } else {
                result.append('%').append(digits.charAt(b >> 4)).append(digits.charAt(b & 15));
            }
        }
        return result.toString();
    }

    public int getMaxPayouts() {
        Object maxPayouts = getData("max_payouts", true);
        return NGEUtils.safeInt(maxPayouts); // Default to 3 if not set
    }

    @Nonnull
    public Duration getPayoutResetInterval() {
        Object resetInterval = getData("payout_reset_interval", true);
        return NGEUtils.safeDurationInSeconds(resetInterval); // Default to 5 minutes if not set
    }

    @Nullable
    public String getCallToAction() {
        Object content = getData("call_to_action", false);
        return content == null ? null : NGEUtils.safeString(content);
    }

    public long getBidMsats() {
        Object bid = getData("bid", true);
        return NGEUtils.safeLong(bid);
    }

    @Nullable
    public Long getMaxRoutingFeeMsats() {
        Object value = getData("max_routing_fee_msats", false);
        if (value == null) return null;
        if (!(value instanceof Number)) throw new IllegalArgumentException("Invalid maximum routing fee");
        double amount = ((Number) value).doubleValue();
        if (!Double.isFinite(amount) || amount < 0 || amount > 9007199254740991D || Math.rint(amount) != amount) {
            throw new IllegalArgumentException("Invalid maximum routing fee");
        }
        return (long) amount;
    }

    public Duration getHoldTime() {
        return NGEUtils.safeDurationInSeconds(getData("hold_time", true));
    }

    public static final int DEFAULT_CONVERSION_DAYS = 7;

    private static int conversionDays(Object value) {
        if (value == null) return DEFAULT_CONVERSION_DAYS;
        if (!(value instanceof Number)) throw new IllegalArgumentException("Invalid conversion window");
        double days = ((Number) value).doubleValue();
        if (days < 1 || days > 30 || days != Math.rint(days)) throw new IllegalArgumentException(
            "Conversion window must be 1 to 30 days"
        );
        return (int) days;
    }

    /** The conversion clock starts only when the delegate receives a valid payment request. */
    public Duration getConversionWindow() {
        return Duration.ofDays(conversionDays(getData("conversion_days", false)));
    }

    public boolean requiresClickConfirmation() {
        Object value = getData("interaction_confirmation", false);
        if (value != null && !(value instanceof Boolean)) {
            throw new IllegalArgumentException("Invalid click confirmation setting");
        }
        return Boolean.TRUE.equals(value);
    }

    public AdActionType getActionType() {
        return AdActionType.fromValue(getTagData("k", true));
    }

    public AdMimeType getMIMEType() {
        return AdMimeType.fromString(getTagData("m", true));
    }

    @Nullable
    public List<AdTaxonomy.Term> getCategories() {
        ArrayList<AdTaxonomy.Term> categories = null;
        for (NostrEvent.TagValue tt : getTag("t")) {
            String t = tt.get(0);
            if (t != null && !t.isEmpty()) {
                if (categories == null) {
                    categories = new ArrayList<>();
                }
                AdTaxonomy.Term term = taxonomy.getById(NGEUtils.safeString(t));
                if (term != null) {
                    categories.add(term);
                }
            }
        }
        return categories;
    }

    /**
     * Compare the signed category IDs directly. The display client may use
     * a different taxonomy snapshot or have no local taxonomy file.
     */
    public boolean matchesAnyCategory(List<AdTaxonomy.Term> categories) {
        for (TagValue tag : getTag("t")) {
            String id = tag.get(0);
            for (AdTaxonomy.Term category : categories) {
                if (category.id().equals(id)) return true;
            }
        }
        return false;
    }

    @Nullable
    public List<String> getLanguages() {
        List<String> langs = null;
        for (NostrEvent.TagValue tt : getTag("l")) {
            String l = tt.get(0);
            if (l != null && !l.isEmpty()) {
                if (langs == null) {
                    langs = new ArrayList<>();
                }
                langs.add(NGEUtils.safeString(l));
            }
        }
        return langs;
    }

    @Nullable
    public List<NostrPublicKey> getTargetedApps() {
        List<TagValue> values = getTag("y");
        if (values == null) return null;
        List<NostrPublicKey> targets = null;
        for (NostrEvent.TagValue t : values) {
            String p = t.get(0);
            if (p != null && !p.isEmpty()) {
                if (targets == null) {
                    targets = new ArrayList<>();
                }
                targets.add(NostrPublicKey.fromHex(p));
            }
        }
        return targets;
    }

    @Nullable
    public List<NostrPublicKey> getTargetedOfferers() {
        List<TagValue> values = getTag("p");
        if (values == null) return null;
        List<NostrPublicKey> targets = null;
        for (NostrEvent.TagValue t : values) {
            String p = t.get(0);
            if (p != null && !p.isEmpty()) {
                if (targets == null) {
                    targets = new ArrayList<>();
                }
                targets.add(NostrPublicKey.fromHex(p));
            }
        }
        return targets;
    }

    public String getAdId() {
        return NGEUtils.safeString(getTagData("d", true));
    }

    @Nullable
    public String getCampaignId() {
        return getTagData("campaign", false);
    }

    @Nullable
    public String getCampaignName() {
        TagValue campaign = getFirstTag("campaign");
        return campaign != null && campaign.size() > 1 ? campaign.get(1) : null;
    }

    /**
     * Returns the pubkey of whom is delegated to handle this bid.
     *
     * @return a {@link NostrPublicKey} to which send the negotiations
     */
    public NostrPublicKey getDelegate() {
        String delegation = getTagData("D", true);
        return NostrPublicKey.fromHex(delegation);
    }

    public AsyncTask<Map<String, Object>> getDecryptedDelegatePayload(NostrSigner signer) {
        TagValue data = getFirstTag("D");
        if (data == null || data.size() < 2) {
            return AsyncTask.failed(new IllegalArgumentException("Bid has no encrypted delegate payload"));
        }
        String encryptedPayload = Objects.requireNonNull(data.get(1));
        if (encryptedPayload.length() > MAX_DELEGATE_PAYLOAD_LENGTH) {
            return AsyncTask.failed(new IllegalArgumentException("Encrypted delegate payload is too large"));
        }
        return signer
            .decrypt(encryptedPayload, getPubkey())
            .then(decrypted -> {
                if (decrypted.length() > MAX_DELEGATE_PAYLOAD_LENGTH) {
                    throw new IllegalArgumentException("Decrypted delegate payload is too large");
                }
                Map<String, Object> payload = NGEPlatform.get().fromJSON(decrypted, Map.class);
                if (payload == null || payload.size() > 8) {
                    throw new IllegalArgumentException("Invalid delegate payload");
                }
                return payload;
            });
    }

    public AdPriceSlot getPriceSlot() {
        return AdPriceSlot.fromString(getTagData("f", true));
    }

    public AdAspectRatio getAspectRatio() {
        return AdAspectRatio.fromString(getTagData("S", true));
    }

    public AdSize getDimensions() {
        return AdSize.fromString(getTagData("s", true));
    }

    @Override
    public void checkValid() throws Exception {
        super.checkValid();
        // Nostr events without an expiration are long-lived by default. Bids require an explicit date.
        String expiration = getFirstTagFirstValue("expiration");
        if (expiration == null || expiration.isEmpty()) throw new Exception("Bid expiration is required");
        Instant latestExpiration = getCreatedAt().plus(MAX_EVENT_LIFETIME);
        if (getExpiration().isAfter(latestExpiration)) {
            throw new Exception(
                "Bid must expire by " + latestExpiration + " (" + MAX_EVENT_LIFETIME.toDays() + " days after creation)"
            );
        }
        String description = getDescription();
        if (description.length() > MAX_DESCRIPTION_LENGTH) throw new Exception("Description is too long");
        String context = getContext();
        if (context != null && context.length() > MAX_CONTEXT_LENGTH) throw new Exception("Context is too long");
        String callToAction = getCallToAction();
        if (callToAction != null && callToAction.length() > MAX_CALL_TO_ACTION_LENGTH) {
            throw new Exception("Call to action is too long");
        }
        if (getContent().length() > 256 * 1024) throw new Exception("Bid content is too large");
        TagValue delegateData = getFirstTag("D");
        if (
            delegateData == null ||
            delegateData.size() < 1 ||
            delegateData.size() > 3 ||
            (
                delegateData.size() > 1 &&
                (delegateData.get(1) == null || delegateData.get(1).length() > MAX_DELEGATE_PAYLOAD_LENGTH)
            )
        ) {
            throw new Exception("Invalid encrypted delegate payload");
        }
        String payload = getPayload();
        String link = NGEUtils.safeString(getData("link", true));
        validateHttpsUrl(link, "link");
        long bidMsats = getBidMsats();
        if (bidMsats <= 0) throw new Exception("Bid amount must be positive");
        getMaxRoutingFeeMsats();
        Duration holdTime = getHoldTime();
        if (holdTime.isZero() || holdTime.isNegative() || holdTime.compareTo(MAX_HOLD_TIME) > 0) {
            throw new Exception("Invalid hold time");
        }
        int maxPayouts = getMaxPayouts();
        if (maxPayouts <= 0 || maxPayouts > 10000) throw new Exception("Invalid maximum payout count");
        Duration payoutResetInterval = getPayoutResetInterval();
        if (
            payoutResetInterval.isZero() ||
            payoutResetInterval.isNegative() ||
            payoutResetInterval.compareTo(MAX_PAYOUT_RESET_INTERVAL) > 0
        ) {
            throw new Exception("Invalid payout reset interval");
        }
        getActionType();
        getConversionWindow();
        requiresClickConfirmation();
        String fragment = URI.create(link).getFragment();
        if (link.contains("$OFFER_ID") || (fragment != null && fragment.contains("nostrads-bid-"))) {
            throw new Exception("Landing URL must not include tracking parameters");
        }
        if (getAdId().trim().isEmpty() || getAdId().length() > 256) throw new Exception("Invalid creative identifier");
        AdMimeType mimeType = getMIMEType();
        if (mimeType == AdMimeType.TEXT_PLAIN) {
            if (payload.length() > MAX_TEXT_PAYLOAD_LENGTH) throw new Exception("Text payload is too long");
        } else {
            validateHttpsUrl(payload, "image payload");
        }

        AdAspectRatio aspectRatio = getAspectRatio();
        if (aspectRatio == null) {
            throw new Exception("Unsupported aspect ratio: " + getTagData("S", true));
        }
        AdSize dimensions = getDimensions();
        if (dimensions == null) {
            throw new Exception("Unsupported dimensions: " + getTagData("s", true));
        }
        getAdId();
        getDelegate();
        AdPriceSlot slot = getPriceSlot();
        if (slot == null) {
            throw new Exception("Unsupported price slot: " + getTagData("f", true));
        }
        if (slot.getValueMsats() > this.getBidMsats()) {
            throw new Exception("Invalid bid slot " + slot + " for amount " + this.getBidMsats() + " msats");
        }
    }

    private static void validateHttpsUrl(String value, String field) throws Exception {
        if (value == null || value.length() > MAX_URL_LENGTH) throw new Exception("Invalid " + field + " URL");
        URI uri = URI.create(value);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null) {
            throw new Exception("Invalid " + field + " URL");
        }
    }

    public static class BidBuilder {

        private final UnsignedNostrEvent event;
        private final Map<String, Object> content = new HashMap<>();
        private final AdTaxonomy taxonomy;
        private NostrPublicKey delegate = null;
        private Map<String, Object> delegatePayload = null;

        public BidBuilder(AdTaxonomy taxonomy, String adId) {
            this.event = new UnsignedNostrEvent();
            this.event.withKind(KIND);
            this.event.withTag("k", "interaction");
            this.event.withTag("d", adId);
            this.taxonomy = taxonomy;
            this.content.put("hold_time", 60);
            this.content.put("max_payouts", 3);
            this.content.put("payout_reset_interval", Duration.ofMinutes(5).getSeconds());
        }

        public BidBuilder withPayoutLimit(int maxPayouts, Duration resetInterval) {
            if (maxPayouts <= 0) throw new IllegalArgumentException("Max payouts must be greater than 0");
            if (resetInterval.isNegative()) throw new IllegalArgumentException("Reset interval cannot be negative");
            this.content.put("max_payouts", maxPayouts);
            this.content.put("payout_reset_interval", resetInterval.getSeconds());
            return this;
        }

        /**
         * Group creatives in the advertiser's console. Each bid keeps its own
         * replaceable event address, spending limit and confirmation credentials.
         */
        public BidBuilder withCampaign(String id, String name) {
            if (id == null || !id.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Invalid campaign ID");
            if (name == null || name.isBlank() || name.length() > 80) {
                throw new IllegalArgumentException("Invalid campaign name");
            }
            this.event.withTag("campaign", id, name);
            return this;
        }

        public BidBuilder withDescription(String description) {
            this.content.put("description", description);
            return this;
        }

        public BidBuilder withContext(String context) {
            this.content.put("context", context);
            return this;
        }

        public BidBuilder withPayload(String payload) {
            this.content.put("payload", payload);
            return this;
        }

        public BidBuilder withLink(String link) {
            this.content.put("link", link);
            return this;
        }

        public BidBuilder withCallToAction(String callToAction) {
            this.content.put("call_to_action", callToAction);
            return this;
        }

        public BidBuilder withBidMsats(long bidMsats) {
            this.content.put("bid", bidMsats);
            return this;
        }

        public BidBuilder withMaxRoutingFeeMsats(long amount) {
            if (amount < 0 || amount > 9007199254740991L) throw new IllegalArgumentException("Invalid maximum routing fee");
            this.content.put("max_routing_fee_msats", amount);
            return this;
        }

        public BidBuilder withHoldTime(Duration holdTime) {
            if (holdTime.isNegative()) throw new IllegalArgumentException("Hold time cannot be negative");
            this.content.put("hold_time", holdTime.getSeconds());
            return this;
        }

        public BidBuilder withConversionDays(int days) {
            content.put("conversion_days", conversionDays(days));
            return this;
        }

        public BidBuilder withClickConfirmation(boolean required) {
            this.content.put("interaction_confirmation", required);
            return this;
        }

        public BidBuilder withActionType(AdActionType actionType) {
            Objects.requireNonNull(actionType);
            return this;
        }

        public BidBuilder withMIMEType(AdMimeType mimeType) {
            this.event.withTag("m", mimeType.toString());
            return this;
        }

        public BidBuilder withPriceSlot(AdPriceSlot priceSlot) {
            this.event.withTag("f", priceSlot.toString());
            return this;
        }

        public BidBuilder withAspectRatio(AdAspectRatio aspectRatio) {
            this.event.withTag("S", aspectRatio.toString());
            return this;
        }

        public BidBuilder withDimensions(AdSize dimensions) {
            this.event.withTag("s", dimensions.toString());
            return this;
        }

        public BidBuilder withExpiration(Instant expireAt) {
            this.event.withExpiration(expireAt);
            return this;
        }

        public BidBuilder withCategory(AdTaxonomy.Term category) {
            this.event.withTag("t", category.id());
            return this;
        }

        public BidBuilder withLanguage(String language) {
            this.event.withTag("l", language);
            return this;
        }

        public BidBuilder whitelistOfferer(NostrPublicKey target) {
            this.event.withTag("p", target.asHex());
            return this;
        }

        public BidBuilder whitelistApp(NostrPublicKey target) {
            this.event.withTag("y", target.asHex());
            return this;
        }

        public BidBuilder withDelegate(NostrPublicKey delegate, Map<String, Object> payload) {
            // this.event.withTag("D", delegate.asHex());
            this.delegate = delegate;
            this.delegatePayload = payload;
            return this;
        }

        private int difficulty;

        public BidBuilder withDifficulty(int bits) {
            if (bits < 0 || bits > AdProfileMetadata.MAX_BID_DIFFICULTY) throw new IllegalArgumentException(
                "Invalid bid difficulty"
            );
            difficulty = bits;
            return this;
        }

        /** Browser bindings can yield between batches and report progress before signing once. */
        protected AsyncTask<SignedNostrEvent> sign(NostrSigner signer, UnsignedNostrEvent unsigned, int bits) {
            return bits == 0 ? signer.sign(unsigned) : signer.powSign(unsigned, bits);
        }

        public AsyncTask<AdBidEvent> build(NostrSigner signer) {
            return NGEPlatform
                .get()
                .wrapPromise((res, rej) -> {
                    if (delegate == null) {
                        res.accept(event);
                        return;
                    } else if (delegatePayload == null) {
                        event.withTag("D", delegate.asHex());
                        res.accept(event);
                    } else {
                        String strDelegatePayload = NGEPlatform.get().toJSON(delegatePayload);
                        signer
                            .encrypt(strDelegatePayload, delegate)
                            .then(encrypted -> {
                                event.withTag("D", delegate.asHex(), encrypted);
                                res.accept(event);
                                return null;
                            })
                            .catchException(rej::accept);
                    }
                })
                .compose(j -> {
                    event.withContent(NGEPlatform.get().toJSON(content));
                    return sign(signer, event, difficulty)
                        .then(signed -> {
                            AdBidEvent adevent = new AdBidEvent(taxonomy, signed);
                            try {
                                adevent.checkValid();
                                if (!hasWork(signed, difficulty)) throw new IllegalStateException(
                                    "Signer did not preserve bid proof of work"
                                );
                            } catch (Exception e) {
                                throw new RuntimeException(e);
                            }
                            return adevent;
                        });
                });
        }
    }
}
