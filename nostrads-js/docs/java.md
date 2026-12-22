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
        AsyncTask<Boolean> showUntilClick(String id, String text, String url);
        void dismiss(String id);
    }

    private final VerifiedNostrPool pool = new VerifiedNostrPool();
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
        pool.connectRelay(new NostrRelay("wss://relay.ngengine.org"));
        pool.connectRelay(new NostrRelay("wss://relay2.ngengine.org"));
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
            (bid, offer) -> view.showUntilClick(
                offer.getId(), bid.getPayload(), bid.getLink()
            ),
            (neg, offer, paid, message) -> view.dismiss(offer.getId()));
    }

    @Override
    public void close() {
        client.unregisterAdspace(slot);
        client.close();
        pool.close();
    }
}
```

## Languages and categories

Configure the slot before calling `registerAdspace`. This example accepts English or Italian and prioritizes video games and entertainment.

```java
AdTaxonomy taxonomy = new AdTaxonomy();
slot.withLanguage("en").withLanguage("it");
slot.withCategory(taxonomy.getById("680"));
slot.withCategory(taxonomy.getById("JLBCU7"));
```

Call `slot.setRequireCategory(true)` to show only ads in at least one selected category. By default, ads in other categories are still eligible.

## Handle a click

Implement `View` on your UI thread. Render the payload as plain text and keep the returned task pending while the ad is visible. On a user click, open the supplied HTTPS URL once and resolve the task with `true`. The client has already substituted the accepted offer ID.

- Resolve with `false` when the user closes the ad without clicking or the UI cannot display it.
- Dismiss only the matching offer ID. Expiry and settlement notifications may arrive after the view has changed.
- Handle an empty queue or failed negotiation asynchronously. Retry later with a delay. Keep the placement alive while negotiations are active, then call `close()` on shutdown.

The result of `load()` reports the interaction. The completion callback receives the negotiation outcome. A click alone does not guarantee settlement.

## Require signed labels

Replace the permissive filter in `load()` with [ModerationLabels.filter](moderation.html#java). This runs before an offer is sent. Leave the rendering callback unchanged.
