# Nostr Ads Network

Decentralized advertising on top of nostr. 
[NIP-AD](NIP-AD.md) · [Integration guides](nostrads-js/docs/index.md) · [Relays and Blossom](nostrads-js/docs/network.md)




## Dependency compatibility

Snapshot builds use nostr4j `0.3.0-SNAPSHOT`. Release builds use nostr4j
`0.4.1`. The catalog pins separate versions for the Common/JVM and TeaVM
platform snapshots because they share a timestamp but have different build
numbers. The JavaScript bindings
use the matching official NGE TeaVM compiler fork, pinned in `gradle.properties`;
upstream TeaVM 0.13 cannot compile the platform’s Cleaner-based resource handling.

Keep these dependencies aligned when refreshing the central catalog. Publishing
this NostrAds update is required before downstream applications can consume its
new binary API compatibility.

## Advertiser console

Open `/console/` to manage campaigns, search and filter signed ads, inspect their
creative and publish revisions. The dashboard distinguishes campaigns returned
by the selected relays from copies saved on this device; relay absence alone
does not prove that a campaign has stopped everywhere.

Use **Log in** to choose a browser extension (NIP-07), a remote signer (NIP-46,
`bunker://` or `nostrconnect://`), an `nsec` key, or an encrypted `ncryptsec` key
(NIP-49). Encrypted keys require their password and support scrypt parameters up
to a 256 MiB memory limit. Signing in with an `nsec` saves the signing key in
local storage. With `ncryptsec`, the console saves only the encrypted key and
asks for your password when you reopen it. The password stays out of storage.
Remote signers retain their connection key, while browser extensions keep
control of the signing key. **Log out** removes the saved account and signs out
other open console tabs. Wallet connections are not saved. Public signed campaigns
and account-specific network preferences are saved locally.

## Javascript Client Library

This is the client library that you can use to connect a webapp to the network.
It uses a subset of the protocol but should be sufficient for the most common use cases.

### Building

```bash
# Install the exact, audited dependency lockfiles
(cd nostrads-bindings4js && npm ci)
(cd nostrads-js && npm ci)

# Compile the js library
./gradlew --no-daemon :nostrads-js:packJsClient

```

you should see two new files being created in `nostrads-js/nostrads-client.js` and `nostrads-js/nostrads-worker.js`.
These together with the optional css `nostrads-js/nostr-ads.css`, are all you need to include in your webapp.

### Initialization

Add this to your pages, make sure to replace `<your_path>` with the path to the files you just built.


```html
<script src="<your_path>/nostrads-client.js"></script>
<script>
    NostrAds({
        appKey: "<npub>", 
        // relays: ["wss://relay.ngengine.org", "wss://relay2.ngengine.org"],
        worker: "<your_path>/nostrads-worker.js", 
        // auth: "<npriv>", 
        // priceSlot: "BTC1_000",
        // category: [],
        // requireCategory: false,
        // languages: [],
        // advertisersWhitelist: [],
        // moderatorKey: "<moderator npub>",
        // moderatorRules: ["example.spam=clear"],
        // mimeTypes: [],
        // Optionally replace the default list of Blossom servers and CDNs.
        // allowedImageOrigins: ["https://blossom.band", "https://image.nostr.build"]
    });
</script>
```

The display client uses the advertiser console’s Blossom servers and CDNs by default.
Set `allowedImageOrigins` to replace them with exact HTTPS origins. An empty list
allows only text ads. The browser needs CORS, `connect-src` access to the hosts and
`blob:` in `img-src`. It rejects redirects and omits credentials and the referrer.

In this snippet:

##### `appKey: "<npub>"` 
the npub you want to receive payouts for interacting with the ads.
This could be a npub you set up for your app, or even the npub of the user if you want the payout to be routed directly to them (eg. as a reward system).
In either case, the npub should have an associated kind 0 event with a lud16 or lud06 address to send the payouts to.


##### `relays: [...]`

Omit this option to connect to the [public NostrAds relays](nostrads-js/docs/network.md).
A custom list replaces the defaults. Java applications can use
`AdNetwork.openRelayPool()` or pass a list of relay URLs to that method.
In the advertiser console, open **Settings** to choose relays and Blossom upload servers.

##### `worker: "<your_path>/nostrads-worker.js"`
is the path to the worker script that you just built.

##### `auth: "<npriv>"`

is a private key that will be used to derivate the public key that identify the user in the advertising network. This identity should not be connected in anyway to the real identity (eg. social identity) of the user, and should be rotated often. The purpose of this identity is to allow and advertiser to reach out again to a specific user, eg. to promote a new product they might be interested in, but it should not be used in a way that makes long-term profiling of the user possible. 
By default leaving this unset will generate a new random private key for the user session, this is generally sufficient.

##### `priceSlot: "BTC..."`

The minimum price for a placement. Choose a [price slot](NIP-AD.md#formats-and-price-slots).
This filters out low-paying ads. By default it is set to `BTC1_000`.

##### `category: [...]`
Select [category IDs](nostrads-js/src/console/data/categories.json) as strings, for example `["150", "680"]`.
By default a matching bid receives a ranking boost and other ads remain eligible.
Set `requireCategory: true` with a nonempty selection to require at least one match.


##### `languages: [...]`
Select [language codes](nostrads-js/src/console/data/languages.json), for example `["en", "it"]`.
An ad must match at least one selected language. Leave unset to allow all languages.


##### `advertisersWhitelist: [...]`
list of npubs of advertisers that are allowed to display ads, this can be used to effectively implement adblocking logic. Leave unset to allow all advertisers.

##### `moderatorKey: "<npub>"`

Pair the trusted key with `moderatorRules`, for example
`["example.spam=clear", "example.rating=general", "example.rating=teen"]`.
[Moderation](NIP-AD.md#optional-moderation-labels) is off by default. When enabled,
every namespace needs a signed label for this exact bid ID. Either rating in this example qualifies.
Configure the delegate independently with `--moderator-key` and repeated `--moderator-rule namespace=value` arguments.

##### `mimeTypes: [...]`
A list of [MIME types](NIP-AD.md#bid-tags) to allow in the ad space. Leave unset to allow all MIME types.


> [!TIP]
> The library runs in a dedicated worker for each page. Private session material is not shared across tabs.


### Usage

Once you have the library set up, it will automatically start looking for ad space to fill in the page.
To define an ad space you can use this html snippet:

```html
<div class="nostr-ddspace" style="width: 250px; height: 250px;"></div>
```

> [!TIP]
> `class="nostr-ddspace"` is very important, since it is used by the library to identify the ad space.
>  Note: `ddspace` is not a typo



Choose [dimensions and aspect ratio](NIP-AD.md#formats-and-price-slots) to fit your placement.


> [!TIP]
> It is not mandatory to set the dimension in the style like this, the library will use whatever actual display size the element has to find the best ad to fill it, so as long as the space ends up with a size that resembles one of the valid ad sizes, it should work. However, specifying the dimensions manually makes things easier and more predictable.

#### Configuring the ad space

You can configure the ad space with attributes on the element:
- appKey
- priceSlot
- mimeTypes
- category
- languages
- advertisersWhitelist
- moderatorKey
- moderatorRules

They are the same attributes set in the [Initialization](#initialization) phase and they will override the values for a specific ad space. The only difference is that arrays are set as comma-separated strings, eg. `languages="en,it"`.


> [!TIP]
> You can add adspaces dynamically to the page, the library will automatically detect them and fill them with ads.



## Delegate Service

If you are an advertiser that wants to self-host, or you want to offer a service to advertisers, you can run a delegate service

The published delegate is a JVM application. Its native safe allocator requires glibc 2.34 or newer; the supported container
uses Eclipse Temurin 21 on Ubuntu Noble and runs as an unprivileged user.

```bash
docker run -d --name nostrads-delegate \
    --read-only --cap-drop=ALL --security-opt=no-new-privileges \
    --tmpfs /tmp:rw,noexec,nosuid,size=16m \
    -v /srv/nostrads-delegate:/data \
    ghcr.io/nostrgameengine/nostrads/nostrads-delegate:latest
```

this will automatically generate a new pubkey that you can see with

```bash
docker logs nostrads-delegate
```

>[!TIP]
> In the snipped above, `/srv/nostrads-delegate` is the path where all persistent data will be stored, including the private key of the delegate service. Change it to a path that suits your needs.

> [!IMPORTANT]
> The container runs as the unprivileged user `10001:10001`, so the host directory mounted on `/data` must be writable by that UID:
> ```bash
> mkdir -p /srv/nostrads-delegate
> chown -R 10001:10001 /srv/nostrads-delegate
> ```


### Configuration
The service will start with sane defaults, and no fees.
You can configure it by appending arguments to the command line, for example, this will list the available options:

```bash
 docker run --name nostrads-delegate \
    ghcr.io/nostrgameengine/nostrads/nostrads-delegate:latest --help
```

To offer [website confirmation](NIP-AD.md#destination-server-click-confirmation),
pass `--confirmation-url https://delegate.example/confirm` and forward that
URL to `http://127.0.0.1:8090/confirm` inside the container. The bundled
Cloudflare Tunnel starts when you set `TUNNEL_TOKEN` or `TUNNEL_TOKEN_FILE`.
The [Compose example](nostrads-delegate/compose.yaml) reads the public URL
from `NOSTRADS_CONFIRMATION_URL`. Keep the tunnel token private.

To collect a fee for each successful negotiation, we can use:

```
docker run -d --name nostrads-delegate \
    -v/srv/nostrads-delegate:/data \
    ghcr.io/nostrgameengine/nostrads/nostrads-delegate:latest \
    --fee 1000:0.02:21000:zap@rblb.it
```

this will collect a fee of 2% with a minimum of 1 sats and a maximum of 21 sats per negotiation, and will send the fee to `zap@rblb.it`.
