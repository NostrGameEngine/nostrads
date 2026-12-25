# NIP-AD · Advertising on Nostr

An advertiser publishes a bid with a creative, a price per qualifying interaction and a delegate. The viewer is the client that offers a placement and displays the creative. The delegate handles reservations and pays the publisher over Lightning.

An interaction starts when a user activates the ad. The advertiser decides what qualifies for payment. Without website confirmation, a valid payment request is sufficient to start settlement. With confirmation enabled, the advertiser website can confirm a visit immediately or wait for a later outcome such as a completed order. The advertiser can keep that rule private.

[Interaction flow](#interaction-flow) · [Tracking interactions](#tracking-interactions) · [Website confirmation](#website-confirmation) · [Performance labels](#performance-labels) · [Proof of work](#adaptive-viewer-work)

## Event reference

| Kind | Signed by | Purpose |
| --- | --- | --- |
| 0 | Delegate or application | Service capabilities or Lightning destination |
| 30100 | Advertiser | Addressable bid with one creative |
| 1985 | Delegate | Optional rating for a creative or its advertiser |
| 30101 | Viewer or delegate | Encrypted negotiation for one bid revision |
| 5 | Advertiser | Cancellation |

Event examples show only `kind`, `tags` and `content`. Replace angle-bracket placeholders with actual values. Public keys and event IDs use lowercase hex. Timestamps use Unix seconds. Quoted field names, tag values and signature inputs are literal protocol strings. Published events still require the standard [NIP-01](https://github.com/nostr-protocol/nips/blob/master/01.md) fields and a valid signature.

Amounts are integer millisatoshis (1,000 msats = 1 sat). A **creative address** is `30100:<advertiser hex>:<d>`. An **event ID** identifies one immutable revision. The **offer ID** identifies one negotiation against that revision.

## Profile discovery

A discoverable delegate signs a kind 0 event with `["t","nip-ad:delegate"]`. Advertisers can use `["t","nip-ad:advertiser"]`. An account MAY announce both roles. Profile updates MUST preserve other active roles, unrelated fields and tags.

Query the relays for delegate profiles with this filter.

```json
{"kinds":[0],"#t":["nip-ad:delegate"],"limit":100}
```

Keep the latest valid profile per public key under NIP-01 replacement rules. A role tag advertises a service. Clients decide which keys they trust and render names and descriptions as plain text. An advertiser MAY enter a delegate key directly.

### Delegate profiles and fees

The delegate MUST sign the profile with the same key named in the bid's `D` tag. It SHOULD publish at startup and when its fees or services change. The following NIP-01 example advertises website confirmation. The `content` field is a JSON string.

```json
{
  "kind": 0,
  "tags": [
    ["t", "nip-ad:delegate"]
  ],
  "content": "{\"nostrads:bid_difficulty\":8,\"website\":\"https://delegate.example.org\",\"nostrads:interaction_confirmation\":{\"url\":\"https://delegate.example.org/api/conversions/record\"},\"about\":\"Handles ad offers and Lightning payouts.\",\"name\":\"Example Delegate\",\"nostrads:fees\":\"2000:0.02:10000\"}"
}
```

| Field in decoded content | Meaning |
| --- | --- |
| `name` or `display_name`, `about` | Display name and short service description. Clients can fall back to the delegate key if the name is missing. |
| `website`, `picture` | Optional public links. |
| `nostrads:bid_difficulty` | Minimum NIP-13 work in bits for each new signed revision. The reference delegate supports 1–22 bits. The console uses 16 if the profile omits the field. |
| `nostrads:fees` | Service fee in the form `min_msats:rate:max_msats`. Use `0:0:0` for free service. Absence means the fee is unknown. |
| `nostrads:interaction_confirmation.url` | Complete HTTPS endpoint chosen by the delegate. The delegate chooses the path, including the root. Omit this capability when confirmation is disabled. See [Confirmation request](#confirmation-request). |

The fee is `floor(bid × rate)` clamped between the nonnegative minimum and maximum. The rate is a decimal fraction from 0 to 1. In this example the delegate charges 2% with a minimum of 2 sats and a maximum of 10 sats. A delegate MUST NOT include wallet connections or confirmation secrets in its public profile.

The publisher signs a kind 0 profile for the public key in the offer’s `y` tag. The delegate resolves the LNURL in `lud06` or, if absent, the Lightning address in `lud16`. The resulting destination must use HTTPS. The viewer can sign the offer with a separate key.

## Bidding event

Kind 30100 carries one creative. The example offers 21 sats, allows a reservation of 120 seconds and gives the advertiser up to seven days to confirm an interaction. Serialize the public bid as a JSON string in `content`. Encrypt the private [delegation payload](#delegation-payload) separately for the key in `D`.

```json
{
  "kind": 30100,
  "tags": [
    ["k", "interaction"],
    ["d", "tour"],
    ["m", "text/plain"],
    ["s", "480x60"],
    ["S", "8:1"],
    ["f", "BTC10_000"],
    ["expiration", "1800742599"],
    ["l", "en"],
    ["D", "<delegate-key>", "<NIP-44 encrypted delegation>"],
    ["nonce", "291", "8"]
  ],
  "content": "{\"payload\":\"Visit\",\"call_to_action\":\"Visit\",\"max_routing_fee_msats\":1000,\"max_payouts\":3,\"link\":\"https://advertiser.example/visit?lang=en#pricing\",\"payout_reset_interval\":300,\"description\":\"Test campaign\",\"hold_time\":120,\"bid\":21000,\"conversion_days\":7,\"interaction_confirmation\":true}"
}
```

Here `tour` is the example creative ID chosen by the advertiser. Wherever this example uses `tour` as a tag value, an address suffix or a tracking field, substitute the value of the bid’s `d` tag. The optional [campaign ID](#campaign) groups multiple creatives, each with its own `d`. The landing page path is independent of both IDs.

### Bid content

| Field | Requirement |
| --- | --- |
| `description` | Description of the product or service, up to 2,048 characters. |
| `payload` | Plain text up to 16,384 characters or an HTTPS image URL matching the `m` tag. |
| `link` | HTTPS destination opened when the user activates the ad. See [Tracking interactions](#tracking-interactions). |
| `bid` | Positive payout per qualifying interaction in msats. |
| `hold_time` | Positive offer lifetime in seconds, up to 86,400. |
| `max_payouts` | Maximum payments per bid per interval, from 1 to 10,000. |
| `payout_reset_interval` | Positive reset interval in seconds, up to 30 days. |
| `interaction_confirmation` | Optional boolean, false by default. When true the website must confirm the interaction. |
| `conversion_days` | Optional integer from 1 to 30, default 7. Applies only when confirmation is required. |
| `max_routing_fee_msats` | Optional nonnegative integer reserve per outgoing payment. If omitted, the delegate uses its configured allowance. |
| `context`, `call_to_action` | Optional context for matching (up to 4,096 characters) and button text (up to 256). |

Both URLs must have a host, contain no credentials and fit within 2,048 characters each. The serialized public content is limited to 262,144 characters.

### Bid tags

| Tag | Meaning |
| --- | --- |
| `d` | Creative identifier unique to the advertiser. |
| `k` | The literal value `interaction` identifies activation of a link, including keyboard activation. It does not specify which outcome the advertiser pays for. |
| `nonce` | NIP-13 counter and committed difficulty for this revision. |
| `m` | One of `text/plain`, `image/png`, `image/jpeg` or `image/gif`. |
| `s`, `S` | Dimensions in pixels and aspect ratio. |
| `f` | Price slot. The bid MUST cover at least the slot amount. |
| `D` | Delegate public key followed by the encrypted [delegation payload](#delegation-payload) required by the reference delegate. |
| `expiration` | Last valid time, at most 3,650 days after creation. |
| `t` | Optional repeatable [category ID](https://github.com/NostrGameEngine/nostrads/blob/master/nostrads/src/main/resources/org/ngengine/nostrads/taxonomy/nostr-content-taxonomy.csv). |
| `l` | Optional, repeatable language code such as `it`, `en` or `pt_BR`. A language filter matches the exact tag value. |
| `p` | Optional repeatable offerer public key. If present, only these signers qualify. |
| `y` | Optional repeatable application public key. If present, only these payout identities qualify. |
| `campaign` | Optional creative grouping, described below. |

When both `p` and `y` are present, the offer signer must match a `p` entry **and** the payout key must match a `y` entry. Omitting either list leaves that dimension unrestricted.

### Campaign

Advertisers can group creatives using the same signed `["campaign", id, name]` tag. The ID is 64 lowercase hexadecimal characters scoped to the advertiser's public key. The public name is a display label of up to 80 characters. Group by author and ID only. For a bid without this tag, use its event ID when adding creatives to it. Each creative has its own `d` tag, budget, cancellation and website confirmation settings. Grouping does not combine offers or spending limits.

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

### Delegation payload

The second value of `D`, after the delegate key, is [NIP-44](https://github.com/nostr-protocol/nips/blob/master/44.md) ciphertext for the named delegate. The reference delegate requires this value to admit the bid. It accepts up to 16,384 characters each for the ciphertext and the decrypted JSON, with at most eight fields. The following example shows the decrypted object.

```json
{"nwc":"<wallet connection URI>","dailyBudget":50000,"confirmationSecret":"<32 random bytes in lowercase hex>","confirmationMode":"browser"}
```

`nwc` authorizes wallet operations. `dailyBudget` sets the local spending ceiling in msats. Only a bid requiring website confirmation may include `confirmationSecret`, and in that case the field is required. The optional `confirmationMode` records the advertiser’s choice of `browser` or `server` integration for the editor. Both use the same confirmation request. Never publish the wallet connection in plaintext.

## Performance labels

A delegate MAY publish a signed [NIP-32](https://github.com/nostr-protocol/nips/blob/master/32.md) label for a creative, its advertiser or both. Publish a separate event for each target. Clients can retrieve these labels before making an offer.

A rating expresses the delegate’s confidence that an interaction will result in payment to the publisher. The scale runs from **0** (lowest confidence) to **10,000** (highest confidence). Each delegate chooses how to calculate the rating. Ratings from different delegates may use different criteria.

### Creative rating

```json
{
  "kind": 1985,
  "tags": [
    ["L", "org.ngengine.nostrads.performance"],
    ["l", "3654", "org.ngengine.nostrads.performance"],
    ["a", "30100:<advertiser-key>:tour"],
    ["sample", "100"],
    ["outcome", "4000", "20"],
    ["expiration", "1798151799"]
  ],
  "content": ""
}
```

### Advertiser rating

```json
{
  "kind": 1985,
  "tags": [
    ["L", "org.ngengine.nostrads.performance"],
    ["l", "3545", "org.ngengine.nostrads.performance"],
    ["p", "<advertiser-key>"],
    ["sample", "250"],
    ["expiration", "1798151799"]
  ],
  "content": ""
}
```

| Tag | Meaning |
| --- | --- |
| `L` | `org.ngengine.nostrads.performance` |
| `l` | Rating as a decimal integer string from 0 to 10,000 inclusive, followed by the same namespace |
| `a` | Exact `30100:author:d` for all revisions of one creative |
| `p` | Advertiser public key for all its creatives observed by this delegate |
| `outcome` | Optional observed payment rate for the last complete ten-minute interval, from 0 to 10,000 in ten-thousandths, followed by its own sample band |
| `sample` | Lower bound on the effective number of interactions behind the rating. Allowed bands are 20, 50, 100, 250, 500, 1,000 and 5,000 |
| `expiration` | Unix timestamp exactly 20 minutes after the label was created |

**Reading the creative example**

- `["sample", "100"]` describes the evidence behind the rating in `l`. Round down to the largest supported band. For example, 137 effective observations fall in the 100 band. A delegate may give less weight to older or repeated observations. Below 20 observations there is no label.
- `["outcome", "4000", "20"]` covers interactions whose deadlines fell in the last complete ten-minute interval. For example, 10 payments out of 25 resolved interactions give 40%, encoded as `4000`. The 25 observations fall in the 20 band. Use the actual resolved count when calculating the rate and truncate to a whole number of ten-thousandths. Count expired unconfirmed interactions as unpaid and leave pending outcomes out. Omit this tag if fewer than 20 effective outcomes are known.

A client can compare an earlier rating with the next interval’s reported outcome for the same delegate and target. Both figures come from the delegate. They provide no independent proof of payment.

Use exactly one target, either `a` or `p`. Do not add `e`, `r` or `t` tags to these reports. Use one namespace, one rating, one sample band, one expiration and at most one `outcome`. Keep `content` empty. Never include a viewer key, an offer ID, an invoice or the advertiser's private conversion rule. A signature authenticates the issuer. It cannot prove the rating is accurate.

The creative address stays the same when the advertiser edits a bid without changing `d`. A new `d` identifies a different creative. The advertiser label still applies if the delegate stays the same.

### Lookup before negotiation

A client requesting both label types can send the following two filters in one subscription. Add all candidate delegates and subjects to their respective arrays. The filters are alternatives. A filter containing both `#a` and `#p` would require both tags on one event.

```json
[
  "REQ", "placement-performance",
  {
    "kinds": [1985],
    "authors": ["<delegate-key>"],
    "#L": ["org.ngengine.nostrads.performance"],
    "#a": ["30100:<advertiser-key>:tour"]
  },
  {
    "kinds": [1985],
    "authors": ["<delegate-key>"],
    "#L": ["org.ngengine.nostrads.performance"],
    "#p": ["<advertiser-key>"]
  }
]
```

For each result, verify its ID, signature, kind, namespace, tag structure, rating, sample band and time bounds. Match **both** the target and the delegate from that bid's `D` tag. Ignore results created in the future. Use the latest valid report for each issuer and target. If no valid label is available, the rating is unknown.

### Optional use by clients

Clients MAY use a creative’s `a` label and its advertiser’s `p` label to order bids before negotiation. They may also ignore either label. Each client chooses its own selection policy. A label cannot authorize a payment or replace the delegate’s acceptance.

## Negotiation events

All messages use kind 30101. Include one `p` for the recipient and one `d` for the referenced event. Only the offer carries a `y` tag, which names the publisher. The delegate uses its presence to route the message before decryption. Serialize the message as JSON, encrypt it with NIP-44 for the recipient in `p`, then sign the event with the ciphertext in `content`. Check the signature, recipient, expected sender, expiration, message type and reference before changing state. In an `offer`, `d` is the **bid event ID**. In each subsequent message, `d` is the **offer event ID**. Neither value is the creative identifier from kind 30100. Only the original viewer and the delegate named in `D` may participate. Receivers must tolerate duplicates. Relays can replace different messages at the same address, so persist accepted terms and settlement state locally.

### Offer

The viewer sends an `offer` to the delegate. The `y` tag names the publisher’s payout key, which can differ from the viewer’s signing key. The viewer sets `expiration` to the offer creation time plus `hold_time`. The delegate must receive a valid offer before that deadline. The viewer cannot require work from the delegate.

```json
{
  "kind": 30101,
  "tags": [
    ["y", "<publisher-key>"],
    ["expiration", "1798150719"],
    ["d", "<bid-id>"],
    ["p", "<delegate-key>"]
  ],
  "content": "<NIP-44 ciphertext>"
}
```

Before encryption, the message is `{"type": "offer"}`.

### Acceptance

The delegate returns `accept_offer` to the viewer. Its `expiration` is the deadline for submitting the payment request. The delegate sets it to the earlier of the bid expiry and the acceptance time plus `hold_time`. The viewer rejects expired acceptances and those extending beyond that hold time. `difficulty` sets the work in bits for the payment request. Zero or an absent field means no work.

```json
{
  "kind": 30101,
  "tags": [
    ["expiration", "1798150719"],
    ["d", "<offer-id>"],
    ["p", "<viewer-key>"]
  ],
  "content": "<NIP-44 ciphertext>"
}
```

Before encryption, the message is `{"difficulty": 6, "type": "accept_offer"}`.

### Payment request

When the user activates the ad, the viewer sends one `payment_request` with the acceptance deadline as its `expiration`. The required `message` is descriptive text. The delegate does not use it to decide whether the interaction qualifies. A positive difficulty requires a `nonce` satisfying the [accepted work requirement](#adaptive-viewer-work). Showing the creative, scrolling, focus and timers MUST NOT trigger this request.

```json
{
  "kind": 30101,
  "tags": [
    ["expiration", "1798150719"],
    ["d", "<offer-id>"],
    ["p", "<delegate-key>"],
    ["nonce", "5", "6"]
  ],
  "content": "<NIP-44 ciphertext>"
}
```

Before encryption, the message is `{"type": "payment_request", "message": "Interaction started"}`.

### Payout

After successful publisher settlement the delegate can send `payout` to the viewer. The required `message` describes the result. The application does not need to acknowledge receipt. The viewer may already be offline.

```json
{
  "kind": 30101,
  "tags": [
    ["expiration", "1798755400"],
    ["d", "<offer-id>"],
    ["p", "<viewer-key>"]
  ],
  "content": "<NIP-44 ciphertext>"
}
```

Before encryption, the message is `{"type": "payout", "message": "Paid"}`.

### Refusal or withdrawal

Either participant can send `bail`. The required `message` distinguishes `out_of_budget`, `payout_limit`, `expired`, `failed_payment`, `action_incomplete`, `cancelled` and `unknown`. A viewer can release an unused reservation. Withdrawal cannot undo an interaction already recorded for settlement.

```json
{
  "kind": 30101,
  "tags": [
    ["expiration", "1798150719"],
    ["d", "<offer-id>"],
    ["p", "<viewer-key>"]
  ],
  "content": "<NIP-44 ciphertext>"
}
```

Before encryption, the message is `{"type": "bail", "message": "out_of_budget"}`.

## Cancellation event

The advertiser signs a kind 5 deletion request. The console uses an `e` tag for the exact revision and puts a reason in `content`. The `k` tag identifies the target kind.

```json
{
  "kind": 5,
  "tags": [
    ["e", "<bid-id>"],
    ["k", "30100"]
  ],
  "content": "cancelled"
}
```

The reference delegate also accepts an address target such as `["a","30100:<advertiser-key>:tour"]`. In either case it checks the signature and bid author. The request covers only matching revisions created at or before the deletion. A later bid at the same address can be admitted again.

A replacement, cancellation or expiry stops new offers and closes interactions still waiting on that revision. An outstanding offer cannot be transferred to the replacement bid.

## Delegate responsibilities

### Admission and discovery

A delegate MAY limit the number of active creatives. Each creative address consumes at most one slot, including a revision undergoing verification. Editing an admitted bid reuses its slot. A successful relay publication only acknowledges receipt. A profile, a known delegate key and a relay acknowledgement do not guarantee admission. An application MUST wait for a valid `accept_offer` before displaying a creative.

At capacity, a delegate MAY withdraw its own signed discovery profiles using [NIP-09](https://github.com/nostr-protocol/nips/blob/master/09.md). The kind 5 deletion request references the exact profile IDs and kind 0, for example `[["k","0"],["e","<old-profile-id>"]]`. A shared identity SHOULD preserve its other roles by signing an updated profile without the delegate tag. A dedicated identity can stop announcing until capacity returns. To reopen discovery the delegate signs a newer profile with a fresh ID. Relays may retain or replay old profiles. The delegate enforces admission independently and continues to process existing obligations. Clients MUST NOT transfer wallet permissions to a different delegate without advertiser authorization.

Each bid revision MUST meet the delegate's advertised minimum [NIP-13](https://github.com/nostr-protocol/nips/blob/master/13.md) work. Verify a single `nonce` tag, the committed difficulty and the actual leading zero bits of the signed event ID. The example profile requires 8 bits. The delegate never solves a viewer challenge.

### Delegation and budget

To admit a bid, the reference delegate requires enough daily budget to cover at least one payout, applicable fees and routing allowances. At acceptance, check eligibility, the active revision, payout limits, destination and budget. Record the terms and destination for that offer. Acceptance reserves time to interact. Funds are reserved only after the required signals arrive and the delegate has rechecked availability.

The reference delegate tracks spending and payout counts by **creative address** within that delegate. Editing or resuming a creative with the same author and `d` preserves held and spent amounts. A clone has a new `d` and an independent budget. The 24-hour spending window and the payout interval start with the first reservation in each period. A change of delegate does not transfer accounting records.

The delegate uses `dailyBudget` in msats to pace spending. Before paying, reserve the publisher payout and its routing allowance. If a delegate fee is due, also reserve that fee and a second routing allowance. Account for the actual fees returned by the wallet and release any unused reserve. The reserve cannot enforce routing limits at the wallet. The advertiser SHOULD use a dedicated connection with wallet-enforced spending and fee limits because the delegate can use the permissions it receives.

A delegate MUST persist each reservation before initiating payment. Duplicate requests and confirmations for the same offer MUST NOT cause another payment. On a confirmed failure, release only the unspent amount against its original budget and payout windows. If the wallet outcome is unknown, keep the reservation pending until reconciled. A missing relay acknowledgement of the payout event is not a payment failure.

## Interaction flow

The viewer and the delegate receive the same bid through Nostr relays. The viewer opens the advertiser website directly. The website contacts the delegate only when the bid requires confirmation.

```text
Advertiser         Delegate               Viewer           Advertiser website
     |                 |                     |                      |
     |------ bid ----->|                     |                      |
     |--------------- same bid ------------->|                      |
     |                 |<------ offer -------|                      |
     |                 |---- accept_offer -->|                      |
     |                 |                     | display ad           |
     |                 |                     | user interacts       |
     |                 |<- payment_request --|                      |
     |                 |                     |-- open destination ->|
     |                 |<----- confirm interaction (optional) ------|
     |                 | check budget and pay publisher
```

1. The viewer sends an `offer` for one bid revision. The delegate answers with `accept_offer` or `bail`. Display the creative only after acceptance. An unused reservation expires without payment.
2. When the user activates the ad, the viewer opens the landing URL and submits the encrypted `payment_request` with any required proof of work. These operations are independent. The viewer can finish after the first successful relay acknowledgement. That acknowledgement only establishes that a relay accepted the request.
3. The delegate must receive the first valid payment request before the acceptance deadline. Without website confirmation, this is enough to start settlement. Otherwise the delegate waits for both signals for the same bid revision and offer. Either signal can arrive first.
4. The delegate rechecks the active revision, budget and payout limits. If the checks pass, it reserves funds and pays the publisher identified by `y`. The viewer does not have to stay online for a later conversion or acknowledge the payout.

## Tracking interactions

The signed `link` is the advertiser’s ordinary HTTPS destination, for example `https://advertiser.example/visit?lang=en#pricing`. At activation the viewer appends three fields to the URL fragment. Preserve the query and any existing fragment. Use `#` for a new fragment and `&` after existing fragment content. The prefix `nostrads-bid-` is reserved for these fields.

| Field | Value |
| --- | --- |
| `nostrads-bid-author` | Advertiser public key from the signed bid, in lowercase hex |
| `nostrads-bid-d` | Creative identifier from the bid’s `d` tag, percent-encoded as UTF-8 |
| `nostrads-bid-offer` | Signed offer event ID, in lowercase hex |

```text
https://advertiser.example/visit?lang=en#pricing&nostrads-bid-author=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa&nostrads-bid-d=tour&nostrads-bid-offer=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb
```

The website reads `location.hash.slice(1)` with `URLSearchParams`. Require exactly one of each field, verify the expected advertiser and look up the decoded creative identifier in the campaign’s own route table. Ignore unknown or ambiguous values. The advertiser configures the destination for each route. Never accept a delegate URL or a credential from the fragment.

## Website confirmation

When `interaction_confirmation` is true the advertiser chooses what qualifies, such as a visit, signup or purchase. The delegate advertises its HTTPS endpoint in its signed profile. The advertiser provides an independent random 32-byte `confirmationSecret` for each creative through the encrypted delegation. Keep the same author, `d`, delegate endpoint and secret across edits to reuse the installed script.

### Confirmation request

Send an HTTPS POST with `Content-Type: application/json` to the complete `nostrads:interaction_confirmation.url` in the delegate’s signed profile. For the [example profile](#delegate-profiles-and-fees) the destination is `https://delegate.example.org/api/conversions/record`. Preserve the configured path, including any trailing slash. Do not append `/confirm` or follow redirects. Use an absolute HTTPS URL of at most 2,048 characters without credentials, dot segments, query or fragment. The following example uses a fictitious secret.

```json
{
  "author": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
  "d": "tour",
  "offer_id": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
  "secret": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
}
```

Resolve `offer_id` to the accepted bid revision. Check the author and creative against that revision, require an unexpired offer that requires confirmation, and compare the secret to the decrypted value. A successful response acknowledges confirmation only. Settlement also requires the viewer’s signed payment request. Process a given offer at most once regardless of message order or retries.

### Where to keep the secret

- **Browser**. The advertiser can paste one campaign script into static landing pages. It sends confirmation directly on arrival. The secret in the HTML is public to visitors. This mode cannot prove a conversion or a human visit.
- **Server**. The fragment does not reach the server with the page request. Forward only the three identifiers to the advertiser’s own backend. Bind them to the session or order, verify the outcome and send the confirmation using the server-held secret. Never send that secret to the visitor.

Generate a fresh secret before switching a previously public integration to server verification. Republish the bid and update the website. Do the same if a secret is disclosed or the delegate changes.

## Adaptive viewer work

For an interaction requiring confirmation, a delegate MAY ask the viewer for additional [NIP-13](https://github.com/nostr-protocol/nips/blob/master/13.md) work. An earlier unconfirmed interaction can affect a future offer. It cannot change the terms of an accepted offer.

1. The delegate determines the difficulty when accepting an offer and records it for that offer. It sends the value in the encrypted `accept_offer`. Zero means no work is required.
2. The viewer can decline the offer. If it proceeds and the user interacts, the viewer satisfies the advertised difficulty on the signed `payment_request` for this offer.
3. For positive difficulty the delegate MUST check that the request has a single `nonce` tag, that its committed target meets the recorded difficulty and that the event ID satisfies that target. Insufficient work cannot open settlement.
4. This challenge is independent of the advertiser's work on a bid. A viewer cannot impose work on the delegate.

Each delegate chooses how to set the difficulty for future offers.

## Optional moderation labels

Content moderation is independent of performance estimates. It is optional and outside the NostrAds protocol. An application can check labels before making an offer. A delegate can check them independently before accepting. Both checks are off by default. Advertisers cannot set either policy in a bid.

For [NIP-32](https://github.com/nostr-protocol/nips/blob/master/32.md) moderation, look for a signed kind 1985 event from the trusted moderator with an `e` tag for the exact bid ID. A label can cover several bids. An edited bid needs a new label.

```json
{
  "kind": 1985,
  "tags": [
    ["e", "<bid-id>"],
    ["L", "example.spam"],
    ["l", "clear", "example.spam"]
  ],
  "content": ""
}
```

An `e` label applies to that exact revision. An `a` or `p` performance rating cannot satisfy a moderation rule.
