# Java

Use the display client to show ads inside a game or desktop application. Your application owns the UI, the Nostr signer and the relay pool. The display client handles bidding and negotiation.

## Gradle

Add these repositories and dependencies to your application's `build.gradle`. The NGE JVM runtime requires Java 21 or later.

```groovy
repositories {
    mavenCentral()
    maven { url = uri('https://central.sonatype.com/repository/maven-snapshots/') }
}

dependencies {
    implementation 'org.ngengine:nostrads:0.2.0-SNAPSHOT'
    implementation 'org.ngengine:nostr4j:0.3.0-SNAPSHOT'
    implementation 'org.ngengine:nge-platform-common:0.3.0-SNAPSHOT'
    runtimeOnly 'org.ngengine:nge-platform-jvm:0.3.0-SNAPSHOT'
}
```

## Register a placement

This example displays a 256 × 256 text ad. The app key identifies the profile that receives payouts. The generated signer represents the viewer. Use your existing signer for ads restricted to a specific viewer. The client skips ads intended for a different viewer or app before making an offer.

```java
public final class TextPlacement implements AutoCloseable {
    public interface View {
        AsyncTask<Boolean> showUntilInteraction(String id, String text, String url);
        void dismiss(String id);
    }

    private final VerifiedNostrPool pool = AdNetwork.openRelayPool();
    private final AdsDisplayClient client;
    private final Adspace slot;
    private final View view;

    public TextPlacement(String appNpub, View view) throws Exception {
        this.view = view;
        NostrKeyPairSigner viewer = NostrKeyPairSigner.generate();
        slot = new Adspace(
            NostrPublicKey.fromBech32(appNpub), viewer.getPublicKey().await(),
            AdAspectRatio.RATIO_1_1, AdPriceSlot.BTC1_000,
            List.of(AdMimeType.TEXT_PLAIN)
        );
        PenaltyStorage penalties = new PenaltyStorage(
            NGEPlatform.get().getDataStore("my-game", "ad-penalties")
        );
        client = new AdsDisplayClient(pool, viewer, new AdTaxonomy(), penalties,
            (neg, offer, reason) -> view.dismiss(offer.getId()));
        client.registerAdspace(slot);
    }

    public AsyncTask<AdBidEvent> load() {
        Function<AdBidEvent, AsyncTask<Boolean>> filter =
            bid -> AsyncTask.completed(true);
        return client.loadNextAd(slot, 256, 256, filter,
            (bid, offer) -> view.showUntilInteraction(
                offer.getId(), bid.getPayload(), bid.getLink()
            ),
            (neg, offer, submitted, message) -> view.dismiss(offer.getId()));
    }

    @Override
    public void close() {
        client.unregisterAdspace(slot);
        client.close();
        AdNetwork.closeRelayPool(pool);
    }
}
```

## Relay selection

`AdNetwork.openRelayPool()` creates a verified pool and starts connecting to the [public relays](network.html). For a private deployment, pass a replacement list to `AdNetwork.openRelayPool(List.of("wss://relay.example.org"))`. You can also supply your own pool to `AdsDisplayClient`. The client never adds public relays to an existing pool. Close the pool when the last client using it has closed.

## Image hosts

The client skips image bids from unlisted origins before making an offer. The default list in `ImageOrigins.DEFAULTS` contains the console’s Blossom servers and their delivery hosts. Pass a replacement list as the last constructor argument to limit downloads to your own providers.

```java
AdsDisplayClient client = new AdsDisplayClient(pool, viewer, taxonomy, penalties,
    (neg, offer, reason) -> view.dismiss(offer.getId()),
    List.of("https://images.example.org"));
```

Use `List.of()` for text only. Each entry is an exact HTTPS origin, including any nonstandard port. This setting leaves the landing URL unchanged.

In the image renderer, load `client.getImageOrigins().imageUrl(bid)` with redirects disabled. The method returns `null` for text or an unsupported image. For Blossom Band, the client can derive a direct URL on `image.nostr.build` from the blob hash when both providers are allowed. The account subdomain must match the advertiser’s npub or be explicitly listed. For `24242.io` blobs, allow both `https://24242.io` and `https://c.24242.io` to resolve the direct path from the digest. The signed bid stays intact.

## Languages and categories

Configure the slot before calling `registerAdspace`. This example accepts English or Italian and prioritizes video games and entertainment.

```java
AdTaxonomy taxonomy = new AdTaxonomy();
slot.withLanguage("en").withLanguage("it");
slot.withCategory(taxonomy.getById("680"));
slot.withCategory(taxonomy.getById("JLBCU7"));
```

Call `slot.setRequireCategory(true)` to show only ads in at least one selected category. By default, ads in other categories are still eligible.

## Handle an interaction

Implement `View` on your UI thread. Render the payload as plain text and keep the returned task pending while the ad is visible. When the user activates the ad, open the supplied HTTPS URL once and resolve the task with `true`. For a [tracking link](protocol.html#tracking-interactions), `bid.getLink()` substitutes the accepted offer ID.

- Resolve with `false` when the user closes the ad without interacting or the UI cannot display it.
- Dismiss only the matching offer ID. Expiry and delivery notifications may arrive after the view has changed.
- Handle an empty queue or failed negotiation asynchronously. Retry later with a delay. Keep the placement alive while negotiations are active, then call `close()` on shutdown.

The result of `load()` reports the interaction. The completion callback reports submission after the first successful relay acknowledgement. The application can close the placement at that point. Check your receiving wallet for final settlement.

## Performance reports

`loadNextAd` checks the delegate’s [performance labels](protocol.html#performance-labels) before making an offer. A creative keeps its address across edits with the same author and `d`.

## Require signed labels

Replace the permissive filter in `load()` with [ModerationLabels.filter](moderation.html#java). This runs before an offer is sent. Leave the rendering callback unchanged.
