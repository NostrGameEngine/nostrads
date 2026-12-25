# Relays and Blossom

Nostr relays carry campaigns, offers and delegate profiles. Blossom servers store the images. Changing the relays does not change which image hosts a viewer will contact.

## Public defaults

These services offer public access without a password or a paid subscription. Campaigns and uploads still need a Nostr signature. Each operator can set size, retention and rate limits or change access policies. Keep a copy of your creatives.

### Production relays

- `wss://relay.ngengine.org`
- `wss://relay2.ngengine.org`
- `wss://relay.primal.net`
- `wss://relay.damus.io`
- `wss://relay.nostr.net`
- `wss://relay.nostr.com`
- `wss://relay.snort.social`
- `wss://nostr.oxtr.dev`

Keep at least one relay in common with the delegate and publishers you want to reach. The demo has its own relay list and advertiser filter.

### Image servers

| Blossom upload server | Additional delivery origin |
| --- | --- |
| `https://blossom.band` | `https://image.nostr.build` |
| `https://blossom.azzamo.media` | `https://cdn.azzamo.media` |
| `https://24242.io` | `https://c.24242.io` |
| `https://blossom.primal.net` | Direct |
| `https://blossom.yakihonne.com` | Direct |

The display client skips unlisted images before making an offer. The browser requests the selected image without credentials or a referrer and rejects redirects. For Blossom Band and 24242 blobs, the client can use the approved delivery host directly. Each delivery host can see the viewer’s IP address. The landing page opened on interaction is independent of the image host policy.

## Advertiser console

1. Sign in and open **Settings** in the [console](../console/).
2. Enter one `wss://` relay per line and one `https://` Blossom server per line. Each list must contain at least one address. Use the upload server's base URL.
3. Choose **Save**. The browser remembers the lists for this account and network. To follow future changes to the defaults, select **Restore defaults**, then **Save**.

The uploader sends the image to the configured servers in parallel and uses the first successful descriptor. Include only servers you trust with the file. A custom upload server is useful when your publishers also allow its delivery origin. Your console settings cannot add hosts to someone else’s client.

## Java

Use `org.ngengine.nostrads.client.AdNetwork` to create a pool. Its immutable lists are `DEFAULT_RELAYS` and `DEFAULT_BLOSSOM_SERVERS`. The defaults belong to NostrAds. An existing nostr4j pool keeps its own configuration.

```java
VerifiedNostrPool relays = AdNetwork.openRelayPool();
BlossomPool uploads = AdNetwork.openBlossomPool(advertiserSigner);
```

Pass a replacement list to either method. Only advertisers need an upload pool.

```java
VerifiedNostrPool relays = AdNetwork.openRelayPool(List.of("wss://relay.example.org"));
BlossomPool uploads = AdNetwork.openBlossomPool(
    advertiserSigner, List.of("https://media.example.org")
);
```

Release dedicated connections with `AdNetwork.closeRelayPool(relays)` and `uploads.close()` when finished. Keep the connections open while other clients are using them. To control what a viewer downloads, pass the trusted origins to the [Java display client](java.html#image-hosts). An empty image list accepts text ads only. A Java renderer should use the resolved image URL and disable redirects.

## Website owner

The hosted embed uses the production website’s configuration. In a [self-hosted client](web.html#self-host-the-client), set `relays` and `allowedImageOrigins` independently. Omitting either option uses its default. A list replaces that default, including any associated CDNs.

```javascript
const dispose = await NostrAds({
    appKey: 'YOUR_APP_NPUB',
    worker: '/ads/nostrads-worker.js',
    relays: ['wss://relay.example.org'],
    allowedImageOrigins: ['https://media.example.org', 'https://cdn.example.org']
});
```

Use exact HTTPS origins, including any nonstandard port. Subdomains need separate entries. For text only, pass `allowedImageOrigins: []`. The image server must allow cross-origin requests from your website.

When hosting the whole website, edit `console/config.json`. Set `default_relays` for production, `default_blossom_relays` for uploads and `blossom_image_origins` for approved delivery origins keyed by upload server. Changes to this file affect the console and hosted embed. The standalone client uses its own compiled defaults unless you pass explicit options.
