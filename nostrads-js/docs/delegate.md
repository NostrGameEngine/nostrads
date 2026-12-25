# Run a delegate

A delegate stays online to accept offers and pay applications from advertiser-authorized wallets. Keep its identity and persistent data across restarts. Advertisers should grant a dedicated wallet connection with a spending limit.

## Start the service

Build the service from the project root. For a local process without a confirmation endpoint, run the JAR after inspecting its options.

```bash
./gradlew :nostrads-delegate:shadowJar
java -jar nostrads-delegate/dist/portable/nostrads-delegate-fat-all.jar --help
```

Use `--key-file` with a private file containing the delegate key in hexadecimal, or let the service create and store its own key. Use repeated `--relay` options to select relay URLs. Give each instance a distinct identity and data directory.

## Bid work and performance

Set `--min-bid-difficulty 16` to choose the fixed NIP-13 cost of a new bid revision. The signed profile publishes this value. An old creative without the required work needs a new signed revision when submitted to a delegate enforcing this policy.

The delegate can publish signed [performance labels](protocol.html#performance-labels) for creative addresses and advertisers. Keep the delegate running and retain its data volume while interactions await confirmation.

## Require moderation labels

By default the delegate does no label lookups. To require a moderator's approval before accepting each offer, pass both the key and at least one rule.

```bash
--moderator-key "$MODERATOR_NPUB" \
--moderator-rule example.spam=clear \
--moderator-rule example.rating=general \
--moderator-rule example.rating=teen
```

With `--id main`, the equivalent environment variables are `NOSTRADS_DELEGATE_MAIN_MODERATOR_KEY` and `NOSTRADS_DELEGATE_MAIN_MODERATOR_RULE_CSV`. Set the latter to `example.spam=clear,example.rating=general,example.rating=teen`. Include relays that carry the moderator's labels. Both the placement and the delegate must pass their respective [policies](moderation.html).

## Enable website confirmation

Set `--confirmation-url` or `NOSTRADS_CONFIRMATION_URL` to your full HTTPS endpoint, for example `https://delegate.example.org/api/conversions/record`. The delegate listens on the exact path you choose. Forward that path unchanged to `http://127.0.0.1:8090/api/conversions/record` inside the container. Omit credentials, query parameters and fragments. If you change the public URL, update the confirmation code on each advertiser website. The service advertises the capability in its [signed profile](protocol.html#delegate-profiles-and-fees).

For the provided Compose setup, set `DELEGATE_CONFIG_FILE` and `DELEGATE_KEY_FILE` to absolute host paths readable by UID 10001. Use a private key file with mode 0400 or 0600. Set `NOSTRADS_CONFIRMATION_URL` and the private `TUNNEL_TOKEN` in `nostrads-delegate/.env`. The container runs the tunnel when configured. After building the JAR, run the following command.

```bash
docker compose -f nostrads-delegate/compose.yaml up --build -d
```

Keep the data volume. Pending confirmations have fixed deadlines and persist there. Reconcile uncertain wallet outcomes before attempting another payout.

## Fees and budgets

Use `--fee 1000:0.02:21000:fees@example.org` to collect 2% with a minimum of 1 sat and a maximum of 21 sats. The last field is the fee recipient. The service advertises the amounts and rate in the profile. A routing reserve is separate from the service fee. Set hard spending limits in the wallet as well as a daily campaign budget.

The SQLite delegate tracks spending by bid event ID. Publishing a replacement bid starts new spending windows even if the advertiser and creative ID stay the same.

## Storage and admission

Use one process, one signing identity and a local persistent volume per delegate. The server uses SQLite in WAL mode with full synchronization. A second process cannot share the same data directory. Keep the key and configuration backed up separately. A database stores signed events, encrypted wallet grants and payment metadata. Restrict access to the whole volume.

Pass a JSON file with `--config`. Explicit options take precedence over the file, then the instance environment, then defaults. Supply repeated relay URLs together when overriding a list. A minimal file for Compose follows.

```json
{
  "name": "Example Delegate",
  "databasePath": "/data/nostrads.sqlite",
  "relays": ["wss://relay.ngengine.org", "wss://relay2.ngengine.org"],
  "minBidDifficulty": 16,
  "maxCreatives": 0,
  "maxCreativesPerAdvertiser": 0,
  "discoveryEnabled": true,
  "hideWhenFull": true,
  "metricsEnabled": false
}
```

| JSON setting | Default | Effect |
| --- | --- | --- |
| `minBidDifficulty` | 16 | Required work in bits on each advertiser revision, from 1 to 22. |
| `maxCreatives`, `maxCreativesPerAdvertiser` | 0 | Zero means unlimited. Each creative uses one coordinate including any revision under verification. The older `maxCampaignsPerAdvertiser` alias must agree if supplied. |
| `discoveryEnabled`, `hideWhenFull` | true | Allow discovery and withdraw the profile when the global quota fills. Per-advertiser quotas never hide the service. |
| `maxConcurrentNegotiations` | 0 | Automatic worker count, eight per CPU with a minimum of 16 and maximum of 256. |
| `maxConcurrentNegotiationsPerViewer`, `maxConcurrentNegotiationsPerCreative` | 4, 0 | Viewer limit and optional creative limit. Zero disables only the creative limit. |
| `maxQueuedNegotiations`, `maxQueuedNegotiationsPerViewer`, `maxQueueWaitMs` | 2048, 64, 2000 | Waiting evaluations, per-viewer backlog and deadline before acceptance. |
| `maxWaitingOffers`, `minFreeBytes` | 200000, 268435456 | Bound pending interactions and stop new work when disk space is low. |
| `profileCacheEntries`, `profileCacheTtlSeconds` | 10000, 900 | Size and lifetime of the public profile cache. |
| `metricsEnabled` | false | Periodic aggregate log lines. No additional HTTP listener. |

Use the equivalent dashed CLI names, for example `--max-creatives 1000` or `--hide-when-full false`. With `--id main`, use `NOSTRADS_DELEGATE_MAIN_MAX_CREATIVES` for the global quota. Lowering a quota preserves existing slots. At capacity, new coordinates are refused locally even if an old profile is still visible. A new revision can be submitted after capacity returns. See [admission and discovery](protocol.html#admission-and-discovery).

A viewer can submit several offers. The scheduler shares evaluation time across viewers and frees the worker once the offer is evaluated. Waiting for an interaction or website confirmation consumes persistent space. At 100 acceptances per second a 900 second hold can leave 90,000 simultaneous offers. Size the volume and waiting limit accordingly.

## Upgrade from VStore

Stop the previous service and copy the **entire** volume while stopped. Preserve its name, configuration, original key and image digest. Test on a private copy first. Use the same `APP_DATA_DIR` and `--name` as before. The following example uses a key file and a known public key in hex. When the original key lives in VStore, omit `--key-file` and its argument.

```bash
export APP_DATA_DIR=/private/delegate-copy
jar=nostrads-delegate/dist/portable/nostrads-delegate-fat-all.jar
args=(--config /private/delegate.json --key-file /private/delegate.key
      --expected-pubkey "$DELEGATE_PUBKEY" --database-path "$APP_DATA_DIR/nostrads.sqlite")
java -jar "$jar" "${args[@]}" --migrate-vstore --dry-run
java -jar "$jar" "${args[@]}" --migrate-vstore
```

Check the identity, counts, prior window totals and manual reviews before the second command. The importer validates a temporary database and checkpoints it before activation. It preserves source files and refuses to replace a different ledger. Never turn on the old and new processes together. Verify the copy offline and then start the intended instance with the same arguments without migration flags.

## Recovery and operations

When shutting down, send SIGTERM and allow at least the Compose grace period of 60 seconds. Copy the full stopped volume including any WAL and sidecar files. For an online backup use the SQLite online backup API. Never copy just the main file during writes. Restore into an isolated volume and check `PRAGMA integrity_check`, `PRAGMA foreign_key_check`, the identity and the budget windows before reconnecting. Roll back to the old backup only if no new commitments or payments were made since the backup. Otherwise stop outgoing work and reconcile the latest ledger before restarting with a compatible build.

On restart, the delegate subscribes first and replays overlapping ranges. A saturated one-second range that cannot be split remains incomplete. Check recovery warnings and the number of recovered relays. A relay may have deleted events even when it reports end of stored events. Relay history cannot restore financial state.

Review `UNKNOWN` against outgoing wallet transactions by payment hash. The service attempts `lookup_invoice` when available. It keeps funds reserved when a payment outcome or routing charge cannot be established. `FEE_PENDING` means the amount was paid and the routing charge still needs confirmation. Imported records without adequate evidence stay in `legacy_reviews`. Never resend an invoice because a relay failed to acknowledge an event. Check queue depth, expired jobs, dropped work, outstanding deliveries, reserved totals, unknown payments, writer delay, disk space and cache hit counts in the optional metrics.

## Offline checks

Run `--verify-runtime` to test native loading, a SQLite transaction, rollback and reopening without a network. Run `--verify-storage` twice on an isolated volume to check persistence. Both commands exit without starting the service.

```bash
./gradlew :nostrads:test :nostrads-delegate:test :nostrads-delegate:shadowJar
./gradlew :nostrads-delegate:ledgerLoad --args="10000 90000 2000 1"
```

The four benchmark arguments set creative count, preloaded waiting offers, measured offers and percentage of offers with a simulated interaction. The fixture uses a fixed clock, synthetic wallet outcomes and local acknowledgements. Reported acceptance percentiles measure SQLite transactions in microseconds. Measure client-to-relay latency separately.
