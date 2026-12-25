# NostrAds documentation

NostrAds lets a website, game or app display paid ads from Nostr relays. Advertisers set a price per interaction. A delegate handles offers and pays the publisher over Lightning.

## Add a placement

Start with the Nostr profile that should receive payments. Publish a Lightning address in its `lud16` field or an LNURL in `lud06`. You only need the **public** key of that account to configure a placement.

- **[Web & JavaScript](web.html)** — Generate a script and a container, or control placements directly from your own JavaScript.
- **[Java](java.html)** — Register an ad space, render a creative in your UI and report an interaction.
- **[Relays & Blossom](network.html)** — Choose where to publish campaigns and which servers may deliver images.
- **[Moderation labels](moderation.html)** — Choose a signer and the label values your placement accepts.

## How it works

1. The advertiser publishes a bid with a creative, a price and a delegate.
2. The viewer offers a placement to the delegate and displays the creative after acceptance.
3. When the user interacts, the viewer opens the advertiser website and sends the delegate an encrypted payment request. If required, the website confirms a qualifying visit, purchase or other outcome.
4. The delegate checks the budget and pays the publisher. An impression alone earns nothing.

## Run a campaign

Open the [advertiser console](../console/) to publish a campaign. Each creative has its own signed bid and budget. You can [require website confirmation](clicks.html). If you run the payment service, see [Run a delegate](delegate.html).

## Protocol

The [NIP-AD specification](protocol.html) describes the events, labels, work requirements and confirmation messages exchanged by participants.
