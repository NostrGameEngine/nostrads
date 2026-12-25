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

package org.ngengine.nostrads;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.ngengine.blossom4j.BlossomPool;
import org.ngengine.nostr4j.NostrFilter;
import org.ngengine.nostr4j.NostrRelay;
import org.ngengine.nostr4j.event.SignedNostrEvent;
import org.ngengine.nostr4j.event.UnsignedNostrEvent;
import org.ngengine.nostr4j.keypair.NostrPublicKey;
import org.ngengine.nostr4j.pool.ackpolicy.NostrPoolAckPolicy;
import org.ngengine.nostr4j.pool.ackpolicy.NostrPoolAnyAckPolicy;
import org.ngengine.nostr4j.pool.fetchpolicy.NostrWaitForEventFetchPolicy;
import org.ngengine.nostr4j.proto.NostrMessageAck;
import org.ngengine.nostr4j.signer.NostrSigner;
import org.ngengine.nostr4j.utils.UniqueId;
import org.ngengine.nostrads.client.AdNetwork;
import org.ngengine.nostrads.client.advertiser.AdvertiserClient;
import org.ngengine.nostrads.protocol.AdBidEvent;
import org.ngengine.nostrads.protocol.AdProfileMetadata;
import org.ngengine.nostrads.protocol.types.AdActionType;
import org.ngengine.nostrads.protocol.types.AdMimeType;
import org.ngengine.nostrads.protocol.types.AdSize;
import org.ngengine.nostrads.protocol.types.AdTaxonomy;
import org.ngengine.nostrads.types.BidCallback;
import org.ngengine.nostrads.types.BidCancelCallback;
import org.ngengine.nostrads.types.BidsCallback;
import org.ngengine.nostrads.types.ConsoleDataCallback;
import org.ngengine.nostrads.types.Nip01Callback;
import org.ngengine.nostrads.types.PublicKeyCallback;
import org.ngengine.nostrads.types.UploadCallback;
import org.ngengine.platform.AsyncTask;
import org.ngengine.platform.NGEPlatform;
import org.ngengine.platform.teavm.TeaVMJsConverter;
import org.teavm.jso.JSExport;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.browser.Window;
import org.teavm.jso.typedarrays.Int8Array;

public class AdvertiserClientWrapper extends NostrAds {

    private static final Logger logger = Logger.getLogger(AdvertiserClientWrapper.class.getName());
    private static final int WRITE_TIMEOUT_SECONDS = 10;
    private AdvertiserClient advClient;
    private BlossomPool blossomPool;
    private final String[] relays;
    private final String auth;
    private final String[] blossomEndpoints;
    private final JavaContext ctx;

    @JSExport
    public AdvertiserClientWrapper(String[] relays, String auth, String[] blossomEndpoints) throws Exception {
        super();
        this.relays = relays;
        this.auth = auth;
        this.blossomEndpoints = blossomEndpoints;
        this.ctx = new JavaContext();
    }

    protected void init() {
        if (!super.init(relays, auth)) {
            if (pool.getRelays().isEmpty()) {
                for (String relay : relays) pool.addRelay(new NostrRelay(relay));
                configureRelays();
            }
            return;
        }
        configureRelays();
        this.advClient =
            new AdvertiserClient(pool, signer, taxonomy) {
                @Override
                protected AsyncTask<List<AsyncTask<NostrMessageAck>>> publishEvent(SignedNostrEvent event) {
                    return publishToRelays(event, null);
                }
            };
        this.blossomPool = AdNetwork.openBlossomPool(signer, Arrays.asList(blossomEndpoints));
    }

    @JSExport
    public void getPublicKey(PublicKeyCallback callback) throws Exception {
        ctx.run(() -> {
            try {
                init();
                super.getPublicKey(callback);
            } catch (Exception error) {
                callback.accept(null, error.getMessage());
            }
        });
    }

    @JSExport
    protected void getNip01Meta(String pubkey, Nip01Callback callback) {
        ctx.run(() -> {
            try {
                init();
                super.getNip01Meta(pubkey, callback);
            } catch (Exception error) {
                callback.accept(null, error.getMessage());
            }
        });
    }

    @JSExport
    public void close() {
        ctx.run(() -> {
            super.close();
            if (blossomPool != null) blossomPool.close();
        });
    }

    @JSFunctor
    public interface BidWork extends JSObject {
        void find(String json, int bits, PublicKeyCallback callback);
    }

    @JSFunctor
    public interface RelayProgress extends JSObject {
        void update(int accepted, int failed, int total);
    }

    private AdvertiserClient publisher(BidInputObject bid, BidWork work) {
        double bits = bid.getBidDifficulty();
        double days = bid.getConversionDays();
        if (Double.isNaN(bits)) bits = AdProfileMetadata.DEFAULT_BID_DIFFICULTY;
        if (Double.isNaN(days)) days = AdBidEvent.DEFAULT_CONVERSION_DAYS;
        if (bits != (int) bits || days != (int) days) throw new IllegalArgumentException("Expected whole numbers");
        return new AdvertiserClient(pool, signer, taxonomy, (int) bits, (int) days) {
            @Override
            protected AdBidEvent.BidBuilder newBuilder(String id) {
                return new AdBidEvent.BidBuilder(taxonomy, id) {
                    @Override
                    protected AsyncTask<SignedNostrEvent> sign(NostrSigner source, UnsignedNostrEvent event, int target) {
                        return source
                            .getPublicKey()
                            .compose(key -> {
                                if (event.getCreatedAt() == null) event.createdAt(Instant.now());
                                String json = NGEPlatform
                                    .get()
                                    .toJSON(
                                        List.of(
                                            0,
                                            key.asHex(),
                                            event.getCreatedAt().getEpochSecond(),
                                            event.getKind(),
                                            event.getTagRows(),
                                            event.getContent()
                                        )
                                    );
                                return NGEPlatform
                                    .get()
                                    .<String>wrapPromise((resolve, reject) ->
                                        work.find(
                                            json,
                                            target,
                                            (nonce, error) -> {
                                                if (error != null) reject.accept(
                                                    new IllegalStateException(error)
                                                ); else resolve.accept(nonce);
                                            }
                                        )
                                    );
                            })
                            .compose(nonce -> {
                                event.replaceTag("nonce", nonce, Integer.toString(target));
                                return source.sign(event);
                            });
                    }
                };
            }
        };
    }

    @JSExport
    public void publishNewBid(BidInputObject bid, BidWork work, RelayProgress progress, BidCallback callback) throws Exception {
        ctx.run(() -> {
            try {
                init();
                // Get required string properties
                String description = Objects.requireNonNull(bid.getDescription(), "Description is required");
                String mimeType = Objects.requireNonNull(bid.getMimeType(), "Mime type is required");
                String payload = Objects.requireNonNull(bid.getPayload(), "Payload is required");
                String size = Objects.requireNonNull(bid.getSize(), "Size is required");
                String link = Objects.requireNonNull(bid.getLink(), "Link is required");
                String context = bid.getContext();

                // Get optional string properties
                String callToAction = bid.getCallToAction();
                String delegate = Objects.requireNonNull(bid.getDelegate(), "Delegate is required");

                String nwcUrl = Objects.requireNonNull(bid.getNwc(), "NWC URL is required");
                double dailyBudgetValue = bid.getDailyBudget();
                if (
                    !Double.isFinite(dailyBudgetValue) ||
                    dailyBudgetValue <= 0 ||
                    dailyBudgetValue > 9007199254740991D ||
                    Math.rint(dailyBudgetValue) != dailyBudgetValue
                ) {
                    throw new IllegalArgumentException("Invalid daily budget");
                }
                long budgetMsats = (long) dailyBudgetValue;
                double routingFeeValue = bid.getMaxRoutingFeeMsats();
                if (
                    !Double.isFinite(routingFeeValue) ||
                    routingFeeValue < 0 ||
                    routingFeeValue > 9007199254740991D ||
                    Math.rint(routingFeeValue) != routingFeeValue
                ) {
                    throw new IllegalArgumentException("Invalid maximum routing fee");
                }

                // Get required numeric properties
                long bidMsats = (long) bid.getBid();

                // Get optional numeric property with default
                double expireAtValue = bid.getExpireAt();
                long expireAt = Double.isNaN(expireAtValue) ? -1 : (long) expireAtValue;

                // Get array properties
                String[] categories = bid.getCategory() != null ? bid.getCategory() : null;
                String[] languages = bid.getLanguages() != null ? bid.getLanguages() : null;
                String[] offerersWhitelist = bid.getOfferersWhitelist() != null ? bid.getOfferersWhitelist() : null;
                String[] appsWhitelist = bid.getAppsWhitelist() != null ? bid.getAppsWhitelist() : null;

                // payout limits
                int maxPayouts = bid.getMaxPayouts();
                int payoutResetIntervalSec = bid.getPayoutResetInterval();
                Duration payoutResetInterval = Duration.ofSeconds(payoutResetIntervalSec);

                // Process categories
                List<AdTaxonomy.Term> categoriesList = categories != null
                    ? Arrays.stream(categories).map(t -> taxonomy.getByPath(t)).toList()
                    : null;

                // Process languages
                List<String> languagesList = languages != null ? Arrays.asList(languages) : null;

                // Process whitelist arrays
                List<NostrPublicKey> offerersWhitelistList = offerersWhitelist != null
                    ? Arrays.stream(offerersWhitelist).map(this::pubkeyFromString).toList()
                    : null;

                List<NostrPublicKey> appsWhitelistList = appsWhitelist != null
                    ? Arrays.stream(appsWhitelist).map(this::pubkeyFromString).toList()
                    : null;

                // Convert enums
                AdMimeType mimeTypeEnum = AdMimeType.fromString(mimeType);
                AdSize sizeEnum = Objects.requireNonNull(AdSize.fromString(size), "Invalid size: " + size);
                Duration holdTimeDuration = Duration.ofMinutes(15);

                NostrPublicKey delegatePublicKey = delegate != null ? pubkeyFromString(delegate) : null;
                Instant expireAtInstant = expireAt > 0 ? Instant.ofEpochMilli(expireAt) : null;

                Map<String, Object> delegatePayload = new HashMap<>();
                delegatePayload.put("nwc", nwcUrl);
                delegatePayload.put("dailyBudget", budgetMsats);
                String confirmationSecret = bid.getConfirmationSecret();
                if (confirmationSecret != null && !confirmationSecret.isEmpty()) {
                    if (!confirmationSecret.matches("[0-9a-f]{64}")) throw new IllegalArgumentException(
                        "Invalid confirmation secret"
                    );
                    delegatePayload.put("confirmationSecret", confirmationSecret);
                    delegatePayload.put("confirmationMode", "server".equals(bid.getConfirmationMode()) ? "server" : "browser");
                }

                // Call client
                publisher(bid, work)
                    .newBid(
                        bid.getAdId(),
                        description,
                        context,
                        categoriesList,
                        languagesList,
                        offerersWhitelistList,
                        appsWhitelistList,
                        mimeTypeEnum,
                        payload,
                        sizeEnum,
                        link,
                        callToAction,
                        AdActionType.INTERACTION,
                        bidMsats,
                        holdTimeDuration,
                        delegatePublicKey,
                        delegatePayload,
                        expireAtInstant,
                        maxPayouts,
                        payoutResetInterval,
                        (long) routingFeeValue,
                        bid.getCampaignId(),
                        bid.getCampaignName()
                    )
                    .compose(bidEvent -> {
                        return publishToRelays(bidEvent, progress)
                            .then(r -> {
                                requireAccepted(r);
                                callback.accept(TeaVMJsConverter.toJSObject(bidEvent.toMap()), null);
                                return null;
                            });
                    })
                    .catchException(err -> {
                        callback.accept(null, err.getMessage());
                    });
            } catch (Exception error) {
                callback.accept(null, error.getMessage());
            }
        });
    }

    private void configureRelays() {
        pool.getRelays().forEach(relay -> relay.setAckTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    /**
     * The per-relay ACK clock starts only once the socket sends the event. Also
     * bound the connection wait, starting after signing and proof of work.
     */
    private AsyncTask<List<AsyncTask<NostrMessageAck>>> publishToRelays(SignedNostrEvent event, RelayProgress progress) {
        return NGEPlatform
            .get()
            .wrapPromise((resolve, reject) -> {
                NostrPoolAckPolicy policy = NostrPoolAnyAckPolicy.get();
                if (progress != null) {
                    progress.update(0, 0, pool.getRelays().size());
                    policy = new RelayObserver(progress);
                }
                AsyncTask<List<AsyncTask<NostrMessageAck>>> publication = pool.publish(event, policy);
                int timer = Window.setTimeout(
                    () -> {
                        if (publication.isDone()) return;
                        // Discard unsent writes so a later reconnect cannot replay a
                        // timed-out publication. Reconnect on the next explicit attempt.
                        AdNetwork.closeRelayPool(pool);
                        reject.accept(
                            new IllegalStateException("No relay confirmed the change. Check your connection and retry.")
                        );
                    },
                    WRITE_TIMEOUT_SECONDS * 1000
                );
                publication
                    .then(results -> {
                        Window.clearTimeout(timer);
                        resolve.accept(results);
                        return null;
                    })
                    .catchException(error -> {
                        Window.clearTimeout(timer);
                        reject.accept(error);
                    });
            });
    }

    /**
     * The pool first exposes the writes when a relay responds and stops polling
     * the policy at the first positive ACK. Subscribe once to each write so the
     * UI sees both early failures and late replies without delaying publication.
     */
    private static final class RelayObserver implements NostrPoolAckPolicy {

        private final RelayProgress progress;
        private int total;
        private int accepted;
        private int failed;

        RelayObserver(RelayProgress progress) {
            this.progress = progress;
        }

        @Override
        public NostrMessageAck.Status apply(List<AsyncTask<NostrMessageAck>> results) {
            if (total == 0) {
                total = results.size();
                for (AsyncTask<NostrMessageAck> task : results) {
                    task
                        .then(ack -> {
                            record(ack.getStatus() == NostrMessageAck.Status.SUCCESS);
                            return null;
                        })
                        .catchException(error -> record(false));
                }
            }
            return NostrPoolAnyAckPolicy.get().apply(results);
        }

        private void record(boolean success) {
            if (success) {
                accepted++;
            } else {
                failed++;
            }
            progress.update(accepted, failed, total);
        }
    }

    private static void requireAccepted(List<AsyncTask<NostrMessageAck>> results) {
        for (AsyncTask<NostrMessageAck> task : results) {
            // A successful pool publication can still contain pending tasks.
            if (!task.isDone() || task.isFailed()) continue;
            try {
                if (task.await().getStatus() == NostrMessageAck.Status.SUCCESS) return;
            } catch (Exception ignored) {
                // A failed relay does not invalidate another relay's acknowledgement.
            }
        }
        throw new IllegalStateException("No relay accepted the change. Check your relays and retry.");
    }

    private AdBidEvent ownedBid(String eventJson) throws Exception {
        init();
        SignedNostrEvent event = new SignedNostrEvent(NGEPlatform.get().fromJSON(eventJson, Map.class));
        if (event.getKind() != AdBidEvent.KIND || !event.verify() || !event.getPubkey().equals(signer.getPublicKey().await())) {
            throw new IllegalArgumentException("Open a creative signed by your account");
        }
        return new AdBidEvent(taxonomy, event);
    }

    private Map<String, Object> readDelegateSettings(AdBidEvent bid) throws Exception {
        String encrypted = bid.getFirstTag("D").get(1);
        return NGEPlatform.get().fromJSON(signer.decrypt(encrypted, bid.getDelegate()).await(), Map.class);
    }

    /** Recover editable payment fields only from a verified bid owned by the current signer. */
    @JSExport
    public void getCreativeSettings(String eventJson, ConsoleDataCallback callback) {
        ctx.run(() -> {
            try {
                Map<String, Object> settings = readDelegateSettings(ownedBid(eventJson));
                Object value = settings.get("dailyBudget");
                if (!(value instanceof Number)) throw new IllegalArgumentException("Missing daily budget");
                double amount = ((Number) value).doubleValue();
                if (amount <= 0 || amount > 9007199254740991D || Math.rint(amount) != amount) {
                    throw new IllegalArgumentException("Invalid daily budget");
                }
                // One signer prompt per creative restores both the wallet and the
                // existing website integration. Never invent a replacement secret.
                Map<String, Object> fields = new HashMap<>();
                fields.put("dailyMsats", amount);
                fields.put("nwc", Objects.requireNonNull((String) settings.get("nwc")));
                if (settings.containsKey("confirmationSecret")) fields.putAll(confirmationSettings(settings));
                callback.accept(TeaVMJsConverter.toJSObject(fields), null);
            } catch (Exception error) {
                callback.accept(null, "Could not read the payment settings. Enter the wallet and budget again.");
            }
        });
    }

    private static Map<String, String> confirmationSettings(Map<String, Object> settings) {
        String secret = (String) settings.get("confirmationSecret");
        if (secret == null || !secret.matches("[0-9a-f]{64}")) throw new IllegalArgumentException(
            "Invalid confirmation secret"
        );
        return Map.of("secret", secret, "mode", "server".equals(settings.get("confirmationMode")) ? "server" : "browser");
    }

    @JSExport
    public void getConfirmationSetup(String eventJson, ConsoleDataCallback callback) {
        ctx.run(() -> {
            try {
                Map<String, Object> settings = readDelegateSettings(ownedBid(eventJson));
                callback.accept(TeaVMJsConverter.toJSObject(confirmationSettings(settings)), null);
            } catch (Exception error) {
                callback.accept(null, "Could not decrypt setup code. Log in as the campaign owner and try again.");
            }
        });
    }

    @JSExport
    public void cancelBid(String eventId, BidCancelCallback callback) throws Exception {
        ctx.run(() -> {
            try {
                init();
                advClient
                    .cancelBid(eventId, "cancelled")
                    .then(r -> {
                        requireAccepted(r);
                        callback.accept(null);
                        return null;
                    })
                    .catchException(ex -> {
                        logger.log(Level.SEVERE, "Error cancelling bid", ex);
                        callback.accept(ex.getMessage());
                    });
            } catch (Exception error) {
                callback.accept(error.getMessage());
            }
        });
    }

    private static final int APP_DATA = 30078;

    private static void checkKey(String key) {
        if (key == null || !key.matches("nostrads:(demo|live):(draft|file):[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Invalid private campaign key");
        }
    }

    /**
     * Store private application data for the current advertiser. Replacing a draft with
     * an empty, signed record retires it without requiring future decryption prompts.
     */
    @JSExport
    public void savePrivate(String key, String data, double previous, ConsoleDataCallback callback) {
        ctx.run(() -> {
            try {
                init();
                checkKey(key);
                NostrPublicKey owner = signer.getPublicKey().await();
                long now = Instant.now().getEpochSecond();
                long created = Math.max(now, (long) previous + 1);
                if (created > now + 60) throw new IllegalStateException("Check your clock");
                // Verify the NIP-44 v2 envelope before giving the result to the signer.
                String encrypted = "";
                if (!Objects.requireNonNull(data).isEmpty()) {
                    encrypted = signer.encrypt(data, owner).await();
                    if (
                        encrypted == null ||
                        encrypted.equals(data) ||
                        NGEPlatform.get().base64decodeBuffer(encrypted).get(0) != 2
                    ) {
                        throw new IllegalStateException("NIP-44 encryption failed");
                    }
                }
                UnsignedNostrEvent draft = new UnsignedNostrEvent()
                    .withKind(APP_DATA)
                    .withTag("d", key)
                    .withTag("t", key.substring(0, key.lastIndexOf(':')))
                    .withContent(encrypted)
                    .createdAt(Instant.ofEpochSecond(created));
                SignedNostrEvent signed = signer.sign(draft).await();
                if (
                    !signed.getPubkey().equals(owner) ||
                    !signed.verify() ||
                    !encrypted.equals(signed.getContent()) ||
                    signed.getKind() != APP_DATA ||
                    !key.equals(signed.getFirstTagFirstValue("d")) ||
                    !key.substring(0, key.lastIndexOf(':')).equals(signed.getFirstTagFirstValue("t")) ||
                    signed.getCreatedAt().getEpochSecond() != created
                ) throw new IllegalStateException("Invalid signed draft");
                try {
                    requireAccepted(publishToRelays(signed, null).await());
                } catch (Exception error) {
                    callback.accept(null, "No relay confirmed the private save. Check your relay settings and retry.");
                    return;
                }
                callback.accept(TeaVMJsConverter.toJSObject(signed.toMap()), null);
            } catch (Exception error) {
                callback.accept(null, "Private save failed. Check your signer’s NIP-44 support and retry.");
            }
        });
    }

    @JSExport
    public void openPrivate(String eventJson, ConsoleDataCallback callback) {
        ctx.run(() -> {
            try {
                init();
                SignedNostrEvent event = new SignedNostrEvent(NGEPlatform.get().fromJSON(eventJson, Map.class));
                NostrPublicKey owner = signer.getPublicKey().await();
                checkKey(event.getFirstTagFirstValue("d"));
                if (event.getKind() != APP_DATA || !owner.equals(event.getPubkey()) || !event.verify()) {
                    throw new IllegalArgumentException("Invalid private campaign");
                }
                String data = signer.decrypt(event.getContent(), owner).await();
                callback.accept(TeaVMJsConverter.toJSObject(Map.of("data", data)), null);
            } catch (Exception error) {
                callback.accept(null, "Could not unlock private campaign data with this signer.");
            }
        });
    }

    /**
     * Stream verified results to the dashboard while slower relays are still catching up.
     * The final callback reports the complete snapshot collected within the query window.
     */
    private void listOwnedEvents(
        NostrPublicKey owner,
        NostrFilter filter,
        int kind,
        BidCallback onEvent,
        BidsCallback callback
    ) {
        NostrWaitForEventFetchPolicy policy = NostrWaitForEventFetchPolicy.get(
            event -> {
                if (!owner.equals(event.getPubkey()) || event.getKind() != kind) return false;
                if (onEvent != null) onEvent.accept(TeaVMJsConverter.toJSObject(event.toMap()), null);
                return true;
            },
            -1,
            true,
            Duration.ofSeconds(6)
        );
        pool
            .fetch(List.of(filter), policy)
            .then(events -> {
                JSObject[] result = events
                    .stream()
                    .map(event -> TeaVMJsConverter.toJSObject(event.toMap()))
                    .toArray(JSObject[]::new);
                callback.accept(result, null);
                return null;
            })
            .catchException(error -> callback.accept(null, "Could not refresh advertiser data."));
    }

    @JSExport
    public void listPrivate(String scope, String[] keys, BidsCallback callback) {
        ctx.run(() -> {
            try {
                init();
                NostrPublicKey owner = signer.getPublicKey().await();
                if (!scope.matches("nostrads:(live|demo):(draft|file)")) throw new IllegalArgumentException();
                NostrFilter filter = new NostrFilter().withKind(APP_DATA).withAuthor(owner).withTag("t", scope);
                if (keys.length > 0) filter.withTag("d", keys);
                listOwnedEvents(owner, filter, APP_DATA, null, callback);
            } catch (Exception error) {
                callback.accept(null, "Could not refresh private campaigns.");
            }
        });
    }

    /**
     * A relay may still return the bid after another relay accepted its withdrawal.
     * Only consider deletion requests by this advertiser for the bidding event kind.
     */
    @JSExport
    public void listWithdrawals(BidCallback onEvent, BidsCallback callback) {
        ctx.run(() -> {
            try {
                init();
                NostrPublicKey owner = signer.getPublicKey().await();
                NostrFilter filter = new NostrFilter()
                    .withKind(5)
                    .withAuthor(owner)
                    .withTag("k", String.valueOf(AdBidEvent.KIND));
                listOwnedEvents(owner, filter, 5, onEvent, callback);
            } catch (Exception error) {
                callback.accept(null, "Could not refresh withdrawals.");
            }
        });
    }

    @JSExport
    public void listBids(BidCallback onEvent, BidsCallback callback) {
        ctx.run(() -> {
            try {
                init();
                NostrPublicKey owner = signer.getPublicKey().await();
                listOwnedEvents(
                    owner,
                    new NostrFilter().withKind(AdBidEvent.KIND).withAuthor(owner),
                    AdBidEvent.KIND,
                    onEvent,
                    callback
                );
            } catch (Exception error) {
                callback.accept(null, "Could not load bids.");
            }
        });
    }

    @JSExport
    public void uploadImage(Int8Array imageBuffer, String mimeType, UploadCallback callback) {
        ctx.run(() -> {
            try {
                init();
                String fileName = "img-" + UniqueId.getNext();
                String ext = AdMimeType.fromString(mimeType).toString().split("/")[1];
                if (ext.equals("jpeg")) {
                    ext = "jpg";
                }
                fileName += "." + ext;

                byte imageData[] = imageBuffer.toJavaArray();

                this.blossomPool.upload(ByteBuffer.wrap(imageData), fileName, mimeType)
                    .then(desc -> {
                        Map<String, Object> descMap = desc.toMap();
                        JSObject descObj = TeaVMJsConverter.toJSObject(descMap);
                        callback.accept(descObj, null);
                        return null;
                    })
                    .catchException(ex -> {
                        callback.accept(null, ex.getMessage());
                    });
            } catch (Exception error) {
                callback.accept(null, error.getMessage());
            }
        });
    }

    @JSExport
    public void deleteImage(String hash, UploadCallback callback) {
        ctx.run(() -> {
            try {
                init();
                this.blossomPool.delete(hash)
                    .then(r -> {
                        callback.accept(null, null);
                        return null;
                    })
                    .catchException(ex -> {
                        logger.log(Level.SEVERE, "Error deleting image", ex);
                        callback.accept(null, ex.getMessage());
                    });
            } catch (Exception error) {
                callback.accept(null, error.getMessage());
            }
        });
    }
}
