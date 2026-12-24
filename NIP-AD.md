# NIP-AD · Advertising on Nostr

NIP-AD lets an application offer ad space and receive Lightning payments for clicks. Advertisers publish signed bids. A delegate accepts offers and pays the application on the advertiser's behalf. Each publisher chooses which bids to consider.

## How a click is paid

1. An **advertiser** signs one [bid](#bidding-event) per creative. The public bid identifies its delegate. Private wallet permissions go inside the encrypted delegation payload.
2. An **offerer** finds a bid that fits the placement, applies any [moderation rules](#optional-moderation-labels) and sends the delegate an encrypted offer. The `y` tag identifies the application that should receive payment.
3. The **delegate** checks the bid, targeting, eligibility and limits. It accepts the offer for a bounded time or declines it. The offerer displays the ad only after acceptance.
4. A click opens the advertiser's website directly. The offerer sends a `payment_request`. For bids requiring [click confirmation](#destination-server-click-confirmation), the website independently authenticates the visit to the delegate.
5. The delegate checks the budget, pays the application's Lightning address and sends a payout notice. An expired or cancelled offer cannot be paid.

Only a click can trigger a payment request. Rendering an ad, scrolling past it, focusing it or waiting for a timer MUST NOT trigger payment.

| Kind | Purpose | Author |
| --- | --- | --- |
| 0 | Profile and service capabilities | Account owner |
| 30100 | Addressable bid | Advertiser |
| 30101 | Addressable, encrypted negotiation | Offerer or delegate |
| 5 | Request to delete a bid | Advertiser |

All events follow [NIP-01](https://github.com/nostr-protocol/nips/blob/master/01.md). Receivers MUST authenticate IDs and signatures before using an event. Examples abbreviate event IDs, keys and signatures. Amounts are integer millisatoshis (1,000 msats = 1 sat). Timestamps are Unix seconds.

## Profile discovery

A discoverable delegate signs a kind 0 event with `["t","nip-ad:delegate"]`. Advertisers can use `["t","nip-ad:advertiser"]`. An account MAY announce both roles. Profile updates MUST preserve other active roles, unrelated fields and tags.

Query the relays for delegate profiles with this filter.

```json
{"kinds":[0],"#t":["nip-ad:delegate"],"limit":100}
```

Keep the latest valid profile per public key under NIP-01 replacement rules. A role tag advertises a service. Clients decide which keys they trust and render names and descriptions as plain text. An advertiser MAY enter a delegate key directly.

### Admission and discovery

A delegate MAY limit the number of active creatives. Each advertiser and bid `d` coordinate consumes at most one slot, including revisions in verification. Editing an admitted bid reuses its slot. A successful relay publication only acknowledges receipt. A profile, a known delegate key and a relay acknowledgement do not guarantee admission. An application MUST wait for a valid `accept_offer` before displaying a creative.

At capacity, a delegate MAY withdraw its own signed discovery profiles using [NIP-09](https://github.com/nostr-protocol/nips/blob/master/09.md). The kind 5 deletion request references the exact profile IDs and kind 0, for example `[["k","0"],["e","<old-profile-id>"]]`. A shared identity SHOULD preserve its other roles by signing an updated profile without the delegate tag. A dedicated identity can stop announcing until capacity returns. To reopen discovery the delegate signs a newer profile with a fresh ID. Relays may retain or replay old profiles. The delegate enforces admission independently and continues to process existing obligations. Clients MUST NOT transfer wallet permissions to a different delegate without advertiser authorization.

### Delegate profiles and fees

The delegate MUST sign the profile with the same key named in the bid's `D` tag. It SHOULD publish at startup and when its fees or services change. The following NIP-01 example advertises website confirmation. The `content` field is a JSON string.

```json
{
  "id": "<event ID>",
  "pubkey": "<delegate public key>",
  "created_at": 1770000000,
  "kind": 0,
  "tags": [["t", "nip-ad:delegate"]],
  "content": "{\"name\":\"Example Delegate\",\"about\":\"Handles ad offers and Lightning payouts.\",\"website\":\"https://delegate.example.org\",\"nostrads:fees\":\"2000:0.02:10000\",\"nostrads:click_confirmation\":{\"url\":\"https://delegate.example.org/confirm\"}}",
  "sig": "<signature>"
}
```

| Field in decoded content | Meaning |
| --- | --- |
| `name` or `display_name`, `about` | Required display name and short service description. |
| `website`, `picture` | Optional public links. |
| `nostrads:fees` | Service fee in the form `min_msats:rate:max_msats`. Use `0:0:0` for free service. Absence means the fee is unknown. |
| `nostrads:click_confirmation.url` | Optional HTTPS endpoint. Omit the entire capability if disabled. |

The fee is `floor(bid × rate)` clamped between the nonnegative minimum and maximum. The rate is a decimal fraction from 0 to 1. In this example the delegate charges 2% with a minimum of 2 sats and a maximum of 10 sats. A delegate MUST NOT include wallet connections or confirmation secrets in its public profile.

## Bidding Event

A kind 30100 event describes one creative. Its address consists of the author, kind and `d` tag. Replacing it creates a new event ID. The following example shows the public fields of a text ad.

```json
{
  "kind": 30100,
  "content": "{\"description\":\"Explore the stars\",\"payload\":\"Book a lunar tour\",\"link\":\"https://example.org/tour?nostrads_offer=$OFFER_ID\",\"bid\":10000,\"max_routing_fee_msats\":1000,\"hold_time\":300,\"click_confirmation\":true,\"max_payouts\":20,\"payout_reset_interval\":86400}",
  "tags": [
    ["k", "click"], ["m", "text/plain"], ["l", "en"],
    ["d", "lunar-tour-square"], ["f", "BTC10_000"],
    ["s", "256x256"], ["S", "1:1"],
    ["D", "<delegate public key>", "<NIP-44 ciphertext>"],
    ["expiration", "1770604800"]
  ]
}
```

### Bid content

| Field | Requirement |
| --- | --- |
| `description` | A human-readable description of the product or service. |
| `payload` | Plain text or an HTTPS image URL matching the `m` tag. |
| `link` | HTTPS destination opened on click. See [Tracking Clicks](#tracking-clicks). |
| `bid` | Positive payout per click in msats. |
| `hold_time` | Positive offer lifetime in seconds, up to 86,400. |
| `max_payouts` | Maximum payments per bid per interval, from 1 to 10,000. |
| `payout_reset_interval` | Positive reset interval in seconds, up to 30 days. |
| `click_confirmation` | Optional boolean, false by default. When true the website must confirm the click. |
| `max_routing_fee_msats` | Optional nonnegative routing reserve per outgoing payment. |
| `context`, `call_to_action` | Optional context for matching and suggested button text. |

### Bid tags

| Tag | Meaning |
| --- | --- |
| `d` | Creative identifier unique to the advertiser. |
| `k` | Always `click`. |
| `m` | One of `text/plain`, `image/png`, `image/jpeg` or `image/gif`. |
| `s`, `S` | Dimensions in pixels and aspect ratio. |
| `f` | Price slot. The bid MUST cover at least the slot amount. |
| `D` | Delegate public key and optional encrypted payload. |
| `expiration` | Last valid time, at most 3,650 days after creation. |
| `t` | Optional repeatable [category ID](https://github.com/NostrGameEngine/nostrads/blob/master/nostrads/src/main/resources/org/ngengine/nostrads/taxonomy/nostr-content-taxonomy.csv). |
| `l` | Optional, repeatable language code such as `it`, `en` or `pt_BR`. A language filter matches the exact tag value. |
| `p` | Optional repeatable offerer public key. If present, only these signers qualify. |
| `y` | Optional repeatable application public key. If present, only these payout identities qualify. |
| `campaign` | Optional creative grouping, described below. |
| `r` | Optional repeatable relay hint for negotiations. |

### Campaign

Advertisers can group creatives using the same signed `["campaign", id, name]` tag. The ID is 64 lowercase hexadecimal characters scoped to the advertiser's public key. The public name is a display label of up to 80 characters. Group by author and ID only. For a bid without this tag, use its event ID when adding creatives to it. Every creative keeps its own `d` tag, budget, cancellation, moderation and click confirmation setup.

### Formats and price slots

| Dimensions | Aspect ratio |
| --- | --- |
| 250x250, 256x256 | 1:1 |
| 480x60, 720x90 | 8:1 |
| 512x128 | 4:1 |
| 512x256 | 2:1 |
| 256x512 | 1:2 |
| 128x512 | 1:4 |

Price slots, in ascending order, are `BTC1_000`, `BTC2_000`, `BTC10_000`, `BTC100_000`, `BTC1_000_000`, `BTC2_000_000`, `BTC5_000_000`, `BTC10_000_000` and `BTC50_000_000`. The number after `BTC` is the slot floor in msats.

### Delegation and budget

The first value of `D` identifies the delegate. If the advertiser supplies wallet permissions, the second value MUST be the JSON payload encrypted for that delegate using [NIP-44](https://github.com/nostr-protocol/nips/blob/master/44.md). Here is an example after decryption.

```json
{"nwc":"nostr+walletconnect://…","dailyBudget":100000,"confirmationSecret":"<64 lowercase hex characters>"}
```

The delegate uses `dailyBudget` in msats to pace spending. Before paying, reserve the publisher payout, service fee and a routing allowance for each payment. Account for the actual fees returned by the wallet and release any unused reserve. The reserve cannot enforce routing limits at the wallet. The advertiser SHOULD use a dedicated connection with wallet-enforced spending and fee limits because the delegate can use the permissions it receives.

A delegate MUST persist each reservation before initiating payment. Duplicate requests and confirmations for the same offer MUST NOT cause another payment. On a confirmed failure, release only the unspent amount against its original budget and payout windows. If the wallet outcome is unknown, keep the reservation pending until reconciled. A missing relay acknowledgement of the payout event is not a payment failure.

## Optional moderation labels

Moderation is optional and outside the NostrAds protocol. An application can check labels before making an offer. A delegate can check them independently before accepting. Both checks are off by default. Advertisers cannot set either policy in a bid.

For [NIP-32](https://github.com/nostr-protocol/nips/blob/master/32.md) moderation, look for a signed kind 1985 event from the trusted moderator with an `e` tag for the exact bid ID. A label can cover several bids. An edited bid needs a new label.

```json
[
  ["e", "<bid ID>"],
  ["L", "example.spam"],
  ["l", "clear", "example.spam"]
]
```

The NostrAds client verifies the signature and checks the newest result in every required namespace. Multiple allowed values in one namespace are alternatives. Missing, expired, conflicting or disallowed results exclude the bid, as does a failed or incomplete lookup.

## Cancellation Event

The advertiser requests cancellation with a signed kind 5 deletion referencing the bid event ID. Delegates MUST verify the author and stop accepting offers for cancelled, superseded or expired bids.

## Negotiation events

The offerer and delegate exchange kind 30101 events. Each `content` is a JSON object encrypted with NIP-44 for the counterparty. The `p` tag is the recipient public key. The `d` tag refers to the bid for the initial offer and to the offer event ID for subsequent messages. An `expiration` tag bounds message validity.

| Encrypted `type` | Sender | Additional fields and behavior |
| --- | --- | --- |
| `offer` | Offerer | Public `y` tag gives the application's payout key. Optional `difficulty` requests NIP-13 proof of work. |
| `accept_offer` | Delegate | Accepts this offer. Optional `difficulty` applies to the payment request. |
| `payment_request` | Offerer | Sent only after the click. Include a short `message` describing the completed action. |
| `payout` | Delegate | Sent after successful payment with a `message` describing settlement. |
| `bail` | Either | Cancels or declines an offer with a reason in `message`. |

On acceptance the delegate fixes the deadline to at most `hold_time`, bounded by bid expiration. Before payment it checks eligibility, budget and payout limits. The recipient is the Lightning address in the `lud16` or `lud06` field of the application's signed kind 0 profile. The delegate MUST pay the agreed bid only once per offer.

Bail reasons include `out_of_budget`, `payout_limit`, `expired`, `failed_payment`, `action_incomplete`, `cancelled` and `unknown`.

## Tracking Clicks

The advertiser MAY include `$OFFER_ID` in the landing URL to correlate a visit with its accepted offer. The offerer replaces it with the signed offer ID before opening the destination. Other query parameters and fragments stay intact.

```text
https://example.org/tour?nostrads_offer=$OFFER_ID
```

Tracking alone does not require the website to contact the delegate. With confirmation disabled, the encrypted click request can trigger normal settlement.

## Destination-server click confirmation

The delegate advertises its HTTPS `/confirm` endpoint in its [signed profile](#delegate-profiles-and-fees). Only delegates with this capability can accept bids with `"click_confirmation": true`. The link must contain `nostrads_offer=$OFFER_ID` exactly once.

The advertiser generates a random 32-byte secret for each creative, shares it with the delegate in the [encrypted payload](#delegation-and-budget) and installs it on the destination server. Keep it out of public events, URLs and browser code.

### Confirmation request

The advertiser backend reads `nostrads_offer` on the landing page, validates the request according to its own policy, and sends an HTTPS POST to the delegate's advertised endpoint. It MUST NOT forward the secret or a confirmation signature to the visitor.

```http
POST /confirm
Content-Type: application/json
X-NostrAds-Signature: <64 lowercase hexadecimal characters>

{"bid_id":"<exact campaign event ID>","offer_id":"<accepted offer event ID>","timestamp":1770000000}
```

Both IDs MUST be 64 lowercase hexadecimal characters. `timestamp` MUST be an integer Unix timestamp in seconds within 300 seconds of the delegate's current time. The signature is lowercase hexadecimal HMAC-SHA256 using the decoded 32-byte creative secret as key and the UTF-8 encoding of this canonical message as input, with literal LF characters between fields and no trailing LF:

```text
nostrads-click
<bid_id>
<offer_id>
<decimal timestamp>
```

The delegate verifies the signature in constant time and matches the bid and offer IDs against an accepted, active offer. A successful response is HTTP 200 with `{"status":"confirmed"}`. Repeated confirmations cannot trigger another payment.

The signed confirmation and encrypted payment request may arrive in either order. The delegate waits for both before normal settlement. If the deadline passes first, the offer expires unpaid. A confirmation records a server acknowledgment and does not prove a human visit.
