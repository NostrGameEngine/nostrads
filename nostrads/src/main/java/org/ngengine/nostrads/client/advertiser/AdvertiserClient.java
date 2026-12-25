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

package org.ngengine.nostrads.client.advertiser;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;
import org.ngengine.nostr4j.NostrPool;
import org.ngengine.nostr4j.event.NostrEvent;
import org.ngengine.nostr4j.event.SignedNostrEvent;
import org.ngengine.nostr4j.event.UnsignedNostrEvent;
import org.ngengine.nostr4j.keypair.NostrPublicKey;
import org.ngengine.nostr4j.nip09.Nip09EventDeletion;
import org.ngengine.nostr4j.proto.NostrMessageAck;
import org.ngengine.nostr4j.signer.NostrSigner;
import org.ngengine.nostr4j.utils.UniqueId;
import org.ngengine.nostrads.protocol.AdBidEvent;
import org.ngengine.nostrads.protocol.AdBidFilter;
import org.ngengine.nostrads.protocol.AdProfileMetadata;
import org.ngengine.nostrads.protocol.types.AdActionType;
import org.ngengine.nostrads.protocol.types.AdAspectRatio;
import org.ngengine.nostrads.protocol.types.AdMimeType;
import org.ngengine.nostrads.protocol.types.AdPriceSlot;
import org.ngengine.nostrads.protocol.types.AdSize;
import org.ngengine.nostrads.protocol.types.AdTaxonomy;
import org.ngengine.platform.AsyncTask;

/**
 * A client for advertisers: it lets create and cancel bids.
 * Bid managment happens through the @{link DelegateService}, so it is not
 * included in this class.
 */
public class AdvertiserClient {

    private static final Logger logger = Logger.getLogger(AdvertiserClient.class.getName());
    protected final NostrPool pool;
    protected final NostrSigner signer;
    protected final AdTaxonomy taxonomy;

    private final int bidDifficulty;
    private final int conversionDays;

    public AdvertiserClient(NostrPool pool, NostrSigner signer, AdTaxonomy taxonomy) {
        this(pool, signer, taxonomy, AdProfileMetadata.DEFAULT_BID_DIFFICULTY, AdBidEvent.DEFAULT_CONVERSION_DAYS);
    }

    protected AdBidEvent.BidBuilder newBuilder(String id) {
        return new AdBidEvent.BidBuilder(taxonomy, id);
    }

    /** Use the chosen delegate's advertised minimum and the advertiser's confirmation window. */
    public AdvertiserClient(NostrPool pool, NostrSigner signer, AdTaxonomy taxonomy, int bidDifficulty, int conversionDays) {
        if (bidDifficulty < 1 || bidDifficulty > AdProfileMetadata.MAX_BID_DIFFICULTY) throw new IllegalArgumentException(
            "Invalid bid difficulty"
        );
        this.bidDifficulty = bidDifficulty;
        this.conversionDays = conversionDays;
        this.pool = pool;
        this.signer = signer;
        this.taxonomy = taxonomy;
    }

    /**
     * Create a new bid event with a random id.
     *
     * @param id                Unique identifier in advertiser’s namespace (null to generate a random one).
     * @param description       User‑facing product/service description.
     * @param context           Natural‑language context for optional semantic
     *                          matching (not displayed). Null if not set.
     * @param categories        the categories of the ad content used for
     *                          filtering and targeting (null if not set).
     * @param languages         the language of the ad content as a two‑letter ISO
     *                          639‑1 code (null if not set).
     * @param offerersWhitelist the pubkeys that are authorized to offer to this bid
     *                          (null to not restrict).
     * @param appsWhitelist     the pubkeys of the applications that are authorized
     *                          to offer to this bid (null to not restrict).
     * @param mimeType          the content format of the ad payload
     * @param payload           Ad payload (text or image URL).
     * @param size              the original dimensions of the ad in pixels
     * @param link              URL opened on interaction.
     * @param callToAction      Button/text prompt (e.g., “Buy now”). The offerer
     *                          may choose to display this prompt as part of the ad,
     *                          or omit it entirely. If not set, the offerer may
     *                          apply a default call-to-action of their own
     *                          choosing. (null if not set)
     * @param actionType        the user action that triggers payment
     * @param bidMsats          The amount in msats the advertiser is willing to pay
     *                          for a successful action (number).
     * @param holdTime          Seconds the advertiser will reserve funds after the
     *                          offer has been accepted, while waiting for the
     *                          action to be completed (number).
     * @param delegate          the pubkey that is delegated to manage the ad
     *                          campaign on behalf of the advertiser
     * @param delegatePayload   A payload containing additional information needed
     *                          by the delegate to fulfill its role (null if not
     *                          set).
     *
     * @return
     */
    public AsyncTask<AdBidEvent> newBid(
        // id and meta
        @Nullable String id,
        @Nonnull String description,
        @Nullable String context,
        @Nullable List<AdTaxonomy.Term> categories,
        @Nullable List<String> languages,
        @Nullable List<NostrPublicKey> offerersWhitelist,
        @Nullable List<NostrPublicKey> appsWhitelist,
        // ad payload
        @Nonnull AdMimeType mimeType,
        @Nonnull String payload,
        @Nonnull AdSize size,
        // link and call to action
        @Nonnull String link,
        @Nullable String callToAction,
        @Nonnull AdActionType actionType,
        // bid props
        long bidMsats,
        @Nonnull Duration holdTime,
        @Nonnull NostrPublicKey delegate,
        @Nullable Map<String, Object> delegatePayload,
        @Nullable Instant expireAt,
        // payouts limit
        @Nonnull Integer maxPayouts,
        @Nonnull Duration payoutResetInterval,
        @Nullable Long maxRoutingFeeMsats
    ) {
        return newBid(
            id,
            description,
            context,
            categories,
            languages,
            offerersWhitelist,
            appsWhitelist,
            mimeType,
            payload,
            size,
            link,
            callToAction,
            actionType,
            bidMsats,
            holdTime,
            delegate,
            delegatePayload,
            expireAt,
            maxPayouts,
            payoutResetInterval,
            maxRoutingFeeMsats,
            null,
            null
        );
    }

    /**
     * Create an independent bid with an optional public campaign ID and name.
     * Use a distinct ad ID for each creative, including those in the same campaign.
     */
    public AsyncTask<AdBidEvent> newBid(
        @Nullable String id,
        @Nonnull String description,
        @Nullable String context,
        @Nullable List<AdTaxonomy.Term> categories,
        @Nullable List<String> languages,
        @Nullable List<NostrPublicKey> offerersWhitelist,
        @Nullable List<NostrPublicKey> appsWhitelist,
        @Nonnull AdMimeType mimeType,
        @Nonnull String payload,
        @Nonnull AdSize size,
        @Nonnull String link,
        @Nullable String callToAction,
        @Nonnull AdActionType actionType,
        long bidMsats,
        @Nonnull Duration holdTime,
        @Nonnull NostrPublicKey delegate,
        @Nullable Map<String, Object> delegatePayload,
        @Nullable Instant expireAt,
        @Nonnull Integer maxPayouts,
        @Nonnull Duration payoutResetInterval,
        @Nullable Long maxRoutingFeeMsats,
        @Nullable String campaignId,
        @Nullable String campaignName
    ) {
        if (id == null) {
            id = UniqueId.getNext();
        }
        AdAspectRatio aspectRatio = size.getAspectRatio();
        AdPriceSlot priceSlot = AdPriceSlot.fromValue(bidMsats);
        AdBidEvent.BidBuilder builder = newBuilder(id).withDifficulty(bidDifficulty);
        if (campaignId != null || campaignName != null) builder.withCampaign(campaignId, campaignName);
        builder.withDescription(description);
        if (categories != null) {
            for (AdTaxonomy.Term category : categories) {
                builder.withCategory(category);
            }
        }
        if (languages != null) {
            for (String lang : languages) {
                builder.withLanguage(lang);
            }
        }

        if (offerersWhitelist != null) {
            for (NostrPublicKey target : offerersWhitelist) {
                builder.whitelistOfferer(target);
            }
        }
        if (appsWhitelist != null) {
            for (NostrPublicKey target : appsWhitelist) {
                builder.whitelistApp(target);
            }
        }
        builder.withMIMEType(mimeType);
        builder.withPayload(payload);
        builder.withDimensions(size);
        builder.withLink(link);
        if (context != null) {
            builder.withContext(context);
        }
        if (callToAction != null) {
            builder.withCallToAction(callToAction);
        }
        builder.withActionType(actionType);
        builder.withBidMsats(bidMsats);
        builder.withHoldTime(holdTime);
        boolean confirmation = delegatePayload != null && delegatePayload.containsKey("confirmationSecret");
        builder.withClickConfirmation(confirmation);
        if (confirmation) builder.withConversionDays(conversionDays);
        builder.withAspectRatio(aspectRatio);
        builder.withPriceSlot(priceSlot);
        if (expireAt != null) {
            builder.withExpiration(expireAt);
        }

        if (maxRoutingFeeMsats != null) builder.withMaxRoutingFeeMsats(maxRoutingFeeMsats);
        builder.withDelegate(delegate, delegatePayload);

        builder.withPayoutLimit(maxPayouts, payoutResetInterval);

        return builder.build(signer);
    }

    /** Wait for all relays by default. Interactive clients can use the pool's first-success policy. */
    protected AsyncTask<List<AsyncTask<NostrMessageAck>>> publishEvent(SignedNostrEvent event) {
        return pool.publish(event).compose(AsyncTask::allSettled);
    }

    /**
     * Publish a bid to the network.
     * @param ev the bid event to publish
     * @return the individual relay results for this publication.
     */
    public AsyncTask<List<AsyncTask<NostrMessageAck>>> publishBid(AdBidEvent ev) {
        return publishEvent(ev);
    }

    /**
     * Cancel a bid by creating a deletion event.
     * @param ev the bid event to cancel
     * @param reason the reason for the cancellation
     * @return the individual relay results for this publication.
     */
    public AsyncTask<List<AsyncTask<NostrMessageAck>>> cancelBid(AdBidEvent ev, String reason) {
        UnsignedNostrEvent cancel = Nip09EventDeletion.createDeletionEvent(reason, ev);
        return signer.sign(cancel).compose(this::publishEvent);
    }

    public AsyncTask<List<AsyncTask<NostrMessageAck>>> cancelBid(String eventId, String reason) {
        UnsignedNostrEvent cancel = Nip09EventDeletion.createDeletionEvent(
            reason,
            new NostrEvent.Coordinates("e", String.valueOf(AdBidEvent.KIND), eventId)
        );
        return signer.sign(cancel).compose(this::publishEvent);
    }

    public AsyncTask<List<AdBidEvent>> listBids() {
        return signer
            .getPublicKey()
            .compose(pubkey -> {
                return pool.fetch(new AdBidFilter().withAuthor(pubkey), -1, true, Duration.ofSeconds(30));
            })
            .then(events -> {
                return events.stream().map(ev -> new AdBidEvent(taxonomy, ev)).collect(java.util.stream.Collectors.toList());
            });
    }
}
