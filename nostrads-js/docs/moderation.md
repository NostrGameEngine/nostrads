# Moderation labels

Moderation is optional and currently sits outside the NostrAds protocol. A moderator publishes signed labels on Nostr. Each website, app or delegate can choose whose labels to trust and which values to accept. Moderation is off by default.

## Web

Open [Website owner](../#get-started), expand **Content moderation** and enable filtering. Enter the moderator’s public key, add the labels you want and generate your snippet.

## Example policy

Suppose your moderator publishes a spam check and an age rating. You want ads marked `clear` for spam and rated either `general` or `teen`.

| Namespace | Allowed value |
| --- | --- |
| `example.spam` | `clear` |
| `example.rating` | `general` |
| `example.rating` | `teen` |

Every namespace must have a matching label. Use the exact names and values your moderator publishes.

## Java

Use the same relay pool as the [display client](java.html). Replace its bid filter with the following callback.

```java
Function<AdBidEvent, AsyncTask<Boolean>> filter = ModerationLabels.filter(
    pool,
    NostrPublicKey.fromBech32(moderatorNpub),
    List.of("example.spam=clear", "example.rating=general", "example.rating=teen")
);
```

Pass `filter` as the fourth argument of `loadNextAd`. To accept an unrestricted placement, pass `bid -> AsyncTask.completed(true)` instead. For a service-wide policy, use the [delegate settings](delegate.html#require-moderation-labels).

## Which label counts

A delegate can also publish [performance reports](protocol.html#performance-labels). These can affect placement even with content moderation off. They follow the creative address and advertiser across edits. A performance report never satisfies a moderation rule.

The client looks for signed [NIP-32 labels](protocol.html#optional-moderation-labels) on the **exact bid event ID**. An edit changes that ID. A single label event may target several IDs. The newest observed verdict in each namespace counts. A disallowed or expired result wins a tie.

Missing labels, conflicting verdicts, a failed lookup or a response reaching the 256-event limit keep the bid out. The lookup uses the configured relays, so verify that the moderator publishes there. A relay may have an incomplete history. An allowed label only describes the signed bid at the time it was checked.
