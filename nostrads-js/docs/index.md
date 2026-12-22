# NostrAds documentation

NostrAds lets a website, game or app display paid ads from Nostr relays. Advertisers set a price per click. A delegate handles offers and pays the publisher over Lightning.

## Add a placement

Start with the Nostr profile that should receive payments. Publish a Lightning address in its `lud16` field or an LNURL in `lud06`. You only need the **public** key of that account to configure a placement.

- **[Web & JavaScript](web.html)** — Generate a script and a container, or control placements directly from your own JavaScript.
- **[Java](java.html)** — Register an ad space, render a creative in your UI and handle a click.
- **[Relays & Blossom](network.html)** — Choose where to publish campaigns and which servers may deliver images.
- **[Moderation labels](moderation.html)** — Choose a signer and the label values your placement accepts.

## How it works

1. The client finds signed bids that fit the placement and checks any moderation rules.
2. It offers the space to a delegate. After acceptance the client renders one creative.
3. Clicking opens the advertiser's destination and triggers an encrypted payment request. A campaign can also require the destination server to confirm the visit.
4. The delegate checks the budget and pays the application. An impression alone earns nothing.

## Run a campaign

Open the [advertiser console](../console/) to publish a campaign. Each creative has its own signed bid and budget. If you have a backend, you can [require website confirmation](clicks.html). If you run the payment service, see [Run a delegate](delegate.html).

The [NIP-AD specification](protocol.html) describes the events, tags and confirmation messages exchanged between implementations.
