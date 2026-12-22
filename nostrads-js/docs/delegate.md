# Run a delegate

A delegate stays online to accept offers and pay applications from advertiser-authorized wallets. Keep its identity and persistent data across restarts. Advertisers should grant a dedicated wallet connection with a spending limit.

## Start the service

Build the service from the project root. For a local process without a confirmation endpoint, run the JAR after inspecting its options.

```bash
./gradlew :nostrads-delegate:shadowJar
java -jar nostrads-delegate/dist/portable/nostrads-delegate-fat-all.jar --help
```

Use `--key-file` with a private file containing the delegate key in hexadecimal, or let the service create and store its own key. Use repeated `--relay` options to select relay URLs. Give each instance a distinct identity and data directory.

## Require labels

By default the delegate does no label lookups. To require a moderator's approval before accepting each offer, pass both the key and at least one rule.

```bash
--moderator-key "$MODERATOR_NPUB" \
--moderator-rule example.spam=clear \
--moderator-rule example.rating=general \
--moderator-rule example.rating=teen
```

With `--id main`, the equivalent environment variables are `NOSTRADS_DELEGATE_MAIN_MODERATOR_KEY` and `NOSTRADS_DELEGATE_MAIN_MODERATOR_RULE_CSV`. Set the latter to `example.spam=clear,example.rating=general,example.rating=teen`. Include relays that carry the moderator's labels. Both the placement and the delegate must pass their respective [policies](moderation.html).

## Enable website confirmation

Set a public HTTPS URL ending in `/confirm` with `--confirmation-url`. Route it to `http://127.0.0.1:8090/confirm` inside the container. The service advertises the capability in its [signed profile](protocol.html#delegate-profiles-and-fees).

For the provided Compose setup, configure `NOSTRADS_CONFIRMATION_URL` and the private `TUNNEL_TOKEN` in `nostrads-delegate/.env`. The container runs the tunnel when configured. After building the JAR, run the following command.

```bash
docker compose -f nostrads-delegate/compose.yaml up --build -d
```

Keep the data volume. Pending confirmations have fixed deadlines and persist there. Reconcile uncertain wallet outcomes before attempting another payout.

## Fees and budgets

Use `--fee 1000:0.02:21000:fees@example.org` to collect 2% with a minimum of 1 sat and a maximum of 21 sats. The last field is the fee recipient. The service advertises the amounts and rate in the profile. A routing reserve is separate from the service fee. Set hard spending limits in the wallet as well as a daily campaign budget.
