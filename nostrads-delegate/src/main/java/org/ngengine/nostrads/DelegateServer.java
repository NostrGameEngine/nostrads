/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 *
 * 1. Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 *
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 *
 * 3. Neither the name of the copyright holder nor the names of its
 *    contributors may be used to endorse or promote products derived from
 *    this software without specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
 * FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
 * DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
 * SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
 * CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
 * OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
 * OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */

package org.ngengine.nostrads;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.ngengine.bolt11.Bolt11NetworkType;
import org.ngengine.nostr4j.keypair.NostrKeyPair;
import org.ngengine.nostr4j.keypair.NostrPrivateKey;
import org.ngengine.nostr4j.keypair.NostrPublicKey;
import org.ngengine.nostr4j.signer.NostrKeyPairSigner;
import org.ngengine.nostrads.client.services.display.ModerationLabels;
import org.ngengine.nostrads.delegate.*;
import org.ngengine.nostrads.delegate.storage.sqlite.*;
import org.ngengine.nostrads.protocol.AdBidEvent;
import org.ngengine.nostrads.protocol.AdProfileMetadata;
import org.ngengine.nostrads.security.VerifiedNostrPool;
import org.ngengine.platform.AsyncTask;
import org.ngengine.platform.NGEPlatform;
import org.ngengine.platform.VStore;
import org.ngengine.saferalloc.SaferAlloc;

public class DelegateServer {

    private static final Map<String, Object> config = new HashMap<>();

    private static final List<String> DEFAULT_RELAYS = List.of(
        "wss://relay.ngengine.org",
        "wss://relay2.ngengine.org",
        "wss://relay.damus.io",
        "wss://relay.primal.net",
        "wss://relay.nostr.band",
        "wss://nostr.rblb.it"
    );
    private static final String TEST_RELAY = "wss://nostr.rblb.it";

    private static String readSecretKeyFile(String filename) throws Exception {
        Path path = Path.of(filename).toAbsolutePath().normalize();
        if (!Files.isRegularFile(path) || Files.size(path) > 256) {
            throw new IllegalArgumentException("Key file must be a small regular file");
        }
        try {
            java.util.Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(path);
            if (
                permissions.contains(PosixFilePermission.GROUP_READ) ||
                permissions.contains(PosixFilePermission.GROUP_WRITE) ||
                permissions.contains(PosixFilePermission.OTHERS_READ) ||
                permissions.contains(PosixFilePermission.OTHERS_WRITE)
            ) {
                throw new IllegalArgumentException("Key file permissions must not grant group or other access");
            }
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX filesystems cannot expose these mode bits.
        }
        String key = Files.readString(path, StandardCharsets.UTF_8).trim();
        if (!key.matches("[0-9a-fA-F]{64}")) throw new IllegalArgumentException("Key file does not contain a private key");
        return key;
    }

    @SuppressWarnings("unchecked")
    private static void load() throws Exception {
        String name = "nostrads-delegate-" + config.getOrDefault("name", "Nostr Ads Delegate");
        Settings settings = Settings.from(config);
        List<String> relays = ((List<String>) config.getOrDefault("relays", DEFAULT_RELAYS)).stream().distinct().toList();
        if (relays.isEmpty() || relays.size() > 64) throw new IllegalArgumentException("Expected 1 to 64 relay URLs");
        for (String relay : relays) {
            java.net.URI uri = java.net.URI.create(relay);
            if (
                !List.of("ws", "wss").contains(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
            ) throw new IllegalArgumentException("Invalid relay");
        }
        if (config.containsKey("confirmationUrl")) AdProfileMetadata.confirmationEndpoint(
            (String) config.get("confirmationUrl")
        );
        boolean migrate = config.containsKey("migrate"), dry = config.containsKey("dry");
        if (dry && !migrate) throw new IllegalArgumentException("--dry-run requires --migrate-vstore");
        boolean existing = !Files.notExists(settings.database(), java.nio.file.LinkOption.NOFOLLOW_LINKS);
        LegacyMigration legacy = migrate || !existing ? new LegacyMigration(name) : null;
        if (!migrate && !existing && legacy.present()) throw new IllegalStateException(
            "Existing VStore requires --migrate-vstore"
        );
        String key = (String) config.remove("key");
        if (migrate && key != null && !config.containsKey("expectedPubkey")) throw new IllegalArgumentException(
            "Supply --expected-pubkey to verify the identity of the source volume"
        );
        if (key == null) {
            VStore store = NGEPlatform.get().getDataStore(name, "key");
            if (!store.exists("key").await()) {
                if (existing || migrate || config.containsKey("expectedPubkey")) throw new IllegalStateException(
                    "Existing instance needs its original key"
                );
                store.createIfAbsent("key", NostrPrivateKey.generate().asHex().getBytes(StandardCharsets.UTF_8)).await();
            }
            key = new String(store.readFully("key").await(), StandardCharsets.UTF_8).trim();
        }
        NostrKeyPairSigner signer = new NostrKeyPairSigner(new NostrKeyPair(NostrPrivateKey.fromHex(key)));
        String owner = signer.getPublicKey().await().asHex();
        if (
            config.containsKey("expectedPubkey") && !owner.equals(config.get("expectedPubkey"))
        ) throw new IllegalArgumentException("Unexpected delegate identity");
        if (migrate) {
            legacy.migrate(settings, signer, config, dry);
            return;
        }
        try (Database db = new Database(settings.database(), owner)) {
            db.verify();
            try (DelegateRuntime runtime = new DelegateRuntime(db, settings, config, signer, relays)) {
                Runtime
                    .getRuntime()
                    .addShutdownHook(
                        new Thread(
                            () -> {
                                try {
                                    runtime.close();
                                } catch (Exception failure) {
                                    System.err.println("Shutdown incomplete");
                                }
                            },
                            "nostrads-delegate-shutdown"
                        )
                    );
                runtime.run(config);
            }
        }
    }

    public static Function<AdBidEvent, AsyncTask<Boolean>> moderationFilter(
        VerifiedNostrPool pool,
        String moderator,
        List<String> rules
    ) {
        if (moderator == null && rules == null) return bid -> AsyncTask.completed(true);
        if (moderator == null || rules == null) {
            throw new IllegalArgumentException("Set both --moderator-key and --moderator-rule");
        }
        NostrPublicKey key = moderator.startsWith("npub1")
            ? NostrPublicKey.fromBech32(moderator)
            : NostrPublicKey.fromHex(moderator);
        return ModerationLabels.filter(pool, key, rules);
    }

    private static String envName(String delegateId) {
        return delegateId.toUpperCase().replaceAll("[^A-Z0-9]+", "_");
    }

    private static String[] processEnvironmentVariables(String args[], String delegateId) {
        String envPrefix = "NOSTRADS_DELEGATE_" + envName(delegateId) + "_";

        // Create a list to hold the environment-based arguments
        List<String> envArgs = new ArrayList<>();

        // Get all environment variables
        Map<String, String> env = System.getenv();

        for (Map.Entry<String, String> entry : env.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();

            if (key.startsWith(envPrefix)) {
                // Extract the argument name (everything after the prefix)
                String argName = key.substring(envPrefix.length());
                boolean isCsv = false;

                if (argName.endsWith("_CSV")) {
                    isCsv = true;
                    argName = argName.substring(0, argName.length() - 4); // Remove the _CSV suffix
                }

                // Convert to lowercase and add dashes
                String arg = "--" + argName.toLowerCase().replace("_", "-");

                if (isCsv) {
                    String[] values = value.split(",");
                    for (String v : values) {
                        envArgs.add(arg);
                        envArgs.add(v.trim());
                    }
                } else {
                    envArgs.add(arg);
                    envArgs.add(value);
                }
            }
        }

        return envArgs.toArray(String[]::new);
    }

    public static void main(String[] args) throws Exception {
        System.out.println("Nostr Ads Delegate Server");
        System.out.println("Starting with " + args.length + " command-line argument(s).");
        String id = null;

        for (int i = 0; i < args.length; i++) {
            String type = args[i];
            if (type.equals("--id") && i + 1 < args.length) {
                id = args[i + 1];
                break;
            }
        }

        if (id == null) {
            for (int i = 0; i < args.length; i++) {
                String type = args[i];
                if (type.equals("--name") && i + 1 < args.length) {
                    id = args[i + 1].replaceAll(" ", "-").toLowerCase();
                    break;
                }
            }
        }

        if (id == null) {
            id = "default";
        }
        config.put("id", id);

        String confirmation = System.getenv("NOSTRADS_CONFIRMATION_URL");
        if (confirmation != null && !confirmation.isBlank()) config.put("confirmationUrl", confirmation);
        String[] env = processEnvironmentVariables(args, id);
        parse(env);
        for (int i = 0; i < args.length; i++) if ("--config".equals(args[i])) {
            config.putAll(NGEPlatform.get().fromJSON(Files.readString(Path.of(args[++i])), Map.class));
        }

        boolean isTestMode = System.getenv().get("NOSTRADS_DELEGATE_" + envName(id) + "_TEST_MODE") != null;
        isTestMode = isTestMode || java.util.Arrays.asList(args).contains("--test");
        if (isTestMode) {
            System.out.println("Running in test mode.");

            ArrayList<String> devArgs = new ArrayList<>();
            devArgs.add("--name");
            devArgs.add("Nostr Ads Test Delegate");

            devArgs.add("--fee");
            devArgs.add("2000:0.02:10000:delegate@lntest.rblb.it");

            devArgs.add("--relay");
            devArgs.add(TEST_RELAY);

            devArgs.add("--network");
            devArgs.add("TESTNET");

            devArgs.addAll(List.of(args));
            args = devArgs.toArray(new String[0]);
        }

        parse(args);
        load();
    }

    private static void parse(String[] args) throws Exception {
        java.util.Set<String> replaced = new java.util.HashSet<>();
        for (int i = 0; i < args.length; i++) {
            String type = args[i];
            try {
                String list =
                    switch (type) {
                        case "--relay" -> "relays";
                        case "--moderator-rule" -> "moderatorRules";
                        case "--allowBidder" -> "biddersWhitelist";
                        case "--allowOfferer" -> "offerersWhitelist";
                        case "--disallowBidder" -> "biddersBlacklist";
                        case "--disallowOfferer" -> "offerersBlacklist";
                        default -> null;
                    };
                if (list != null && replaced.add(list)) config.remove(list);
                switch (type) {
                    case "--name":
                        {
                            String name = args[++i];
                            config.put("name", name);
                            break;
                        }
                    case "--display-name":
                        config.put("displayName", args[++i]);
                        break;
                    case "--about":
                        config.put("about", args[++i]);
                        break;
                    case "--website":
                        config.put("website", args[++i]);
                        break;
                    case "--picture":
                        config.put("picture", args[++i]);
                        break;
                    case "--confirmation-url":
                        config.put("confirmationUrl", AdProfileMetadata.confirmationEndpoint(args[++i]));
                        break;
                    case "--confirmation-bind":
                        config.put("confirmationBind", args[++i]);
                        break;
                    case "--confirmation-port":
                        int port = Integer.parseInt(args[++i]);
                        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid confirmation port");
                        config.put("confirmationPort", port);
                        break;
                    case "--max-campaigns-per-advertiser":
                    case "--max-creatives":
                    case "--max-creatives-per-advertiser":
                    case "--max-concurrent-negotiations":
                    case "--max-concurrent-negotiations-per-viewer":
                    case "--max-concurrent-negotiations-per-creative":
                    case "--max-queued-negotiations":
                    case "--max-queued-negotiations-per-viewer":
                    case "--max-queue-wait-ms":
                    case "--profile-cache-entries":
                    case "--profile-cache-ttl-seconds":
                    case "--max-waiting-offers":
                    case "--min-bid-difficulty":
                    case "--min-free-bytes":
                        config.put(optionName(type), Long.parseLong(args[++i]));
                        break;
                    case "--database-path":
                    case "--expected-pubkey":
                        config.put(optionName(type), args[++i]);
                        break;
                    case "--discovery-enabled":
                    case "--hide-when-full":
                    case "--metrics-enabled":
                        String flag = args[++i];
                        if (!flag.equals("true") && !flag.equals("false")) throw new IllegalArgumentException(
                            "Expected boolean"
                        );
                        config.put(optionName(type), Boolean.valueOf(flag));
                        break;
                    case "--migrate-vstore":
                        config.put("migrate", true);
                        break;
                    case "--dry-run":
                        config.put("dry", true);
                        break;
                    case "--test":
                        break;
                    case "--test-mode":
                    case "--id":
                        i++;
                        break;
                    case "--moderator-key":
                        config.put("moderatorKey", args[++i]);
                        break;
                    case "--moderator-rule":
                        ((List<String>) config.computeIfAbsent("moderatorRules", r -> new ArrayList<String>())).add(args[++i]);
                        break;
                    case "--relay":
                        {
                            List<String> relays = (List<String>) config.computeIfAbsent("relays", r -> new ArrayList<String>());
                            relays.add(args[++i]);
                            break;
                        }
                    case "--key":
                        {
                            System.err.println(
                                "Warning: --key exposes the secret in process metadata; use --key-file instead."
                            );
                            config.put("key", args[++i]);
                            break;
                        }
                    case "--key-file":
                        {
                            config.put("key", readSecretKeyFile(args[++i]));
                            break;
                        }
                    case "--disallowBidder":
                        {
                            List<String> biddersBlacklist = (List<String>) config.computeIfAbsent(
                                "biddersBlacklist",
                                r -> new ArrayList<String>()
                            );
                            biddersBlacklist.add(args[++i]);
                            break;
                        }
                    case "--allowBidder":
                        {
                            List<String> biddersWhitelist = (List<String>) config.computeIfAbsent(
                                "biddersWhitelist",
                                r -> new ArrayList<String>()
                            );
                            biddersWhitelist.add(args[++i]);
                            break;
                        }
                    case "--disallowOfferer":
                        {
                            List<String> offerersBlacklist = (List<String>) config.computeIfAbsent(
                                "offerersBlacklist",
                                r -> new ArrayList<String>()
                            );
                            offerersBlacklist.add(args[++i]);
                            break;
                        }
                    case "--allowOfferer":
                        {
                            List<String> offerersWhitelist = (List<String>) config.computeIfAbsent(
                                "offerersWhitelist",
                                r -> new ArrayList<String>()
                            );
                            offerersWhitelist.add(args[++i]);
                            break;
                        }
                    case "--fee":
                        {
                            // minfeeMsats:percentFee:maxFeeMsats:collectorLnAddress
                            String feeStr = args[++i];
                            String[] parts = feeStr.split(":", 4);
                            if (parts.length != 4) {
                                throw new IllegalArgumentException(
                                    "Invalid fee format, expected minFeeMsats:percentFee:maxFeeMsats:collectorLnAddress"
                                );
                            }
                            long minFeeMsats = Long.parseLong(parts[0]);
                            double percentFee = Double.parseDouble(parts[1]);
                            long maxFeeMsats = Long.parseLong(parts[2]);
                            String collectorLnAddress = parts[3];

                            if (collectorLnAddress != null && !collectorLnAddress.isEmpty()) {
                                config.put("feeCollectorLnAddress", collectorLnAddress);
                            } else {
                                config.remove("feeCollectorLnAddress");
                            }

                            config.put("minFeeMsats", minFeeMsats);
                            config.put("percentFee", percentFee);
                            config.put("maxFeeMsats", maxFeeMsats);
                            break;
                        }
                    case "--network":
                        {
                            String network = args[++i].toUpperCase();
                            Bolt11NetworkType.valueOf(network);
                            config.put("invoiceNetwork", network);
                            break;
                        }
                    case "--max-routing-fee-msats":
                        {
                            long maxRoutingFeeMsats = Long.parseLong(args[++i]);
                            if (maxRoutingFeeMsats < 0) throw new IllegalArgumentException("Routing fee cannot be negative");
                            config.put("maxRoutingFeeMsats", maxRoutingFeeMsats);
                            break;
                        }
                    case "--config":
                        i++;
                        break;
                    case "--help":
                        {
                            System.out.println("Usage: java -jar nostrads-delegate.jar [options]");
                            System.out.println("Options:");
                            System.out.println("  --database-path <file>       SQLite ledger on a private local volume");
                            System.out.println(
                                "  --migrate-vstore [--dry-run] Import the stopped instance without connecting to relays"
                            );
                            System.out.println("  --expected-pubkey <hex>      Require this delegate identity");
                            System.out.println("  --min-bid-difficulty <bits> Required bid work (1 to 22, default 16)");
                            System.out.println("  --max-creatives <n>          Global limit (0 disables quota)");
                            System.out.println("  --max-creatives-per-advertiser <n> Per advertiser limit (0 disables quota)");
                            System.out.println("  --moderator-key <key>        Trusted label signer (npub or hex)");
                            System.out.println("  --moderator-rule <ns=value>  Allowed label (repeatable)");
                            System.out.println("  --relay <url>                Add a relay URL to connect to");
                            System.out.println("  --key <private_key>          Set the private key for the delegate");
                            System.out.println(
                                "  --key-file <path>            Read the private key from a mode 0400 secret file"
                            );
                            System.out.println("  --disallowBidder <pubkey>    Disallow a bidder by their public key");
                            System.out.println("  --allowBidder <pubkey>       Allow a bidder by their public key");
                            System.out.println("  --disallowOfferer <pubkey>   Disallow an offerer by their public key");
                            System.out.println("  --allowOfferer <pubkey>      Allow an offerer by their public key");
                            System.out.println("  --name <name>                Set the name of the delegate server");
                            System.out.println("  --display-name <name>        Public name in the delegate profile");
                            System.out.println("  --about <description>        Public delegate description");
                            System.out.println("  --website <url>              Public delegate website");
                            System.out.println("  --picture <url>              Public delegate profile image");
                            System.out.println(
                                "  --id                         Set the ID of the delegate server (default is name with spaces replaced by dashes)"
                            );
                            System.out.println(
                                "  --fee <minFeeMsats:percentFee:maxFeeMsats:collectorLnAddress> Set the fee structure. eg. 2000:0.05:10000:nostr4j@ln.rblb.it"
                            );
                            System.out.println("  --config <file>              Load configuration from a JSON file");
                            System.out.println(
                                "  --network <network>          Expected BOLT11 network (mainnet, testnet, signet, regtest)"
                            );
                            System.out.println(
                                "  --max-routing-fee-msats <n> Maximum Lightning routing fee per payment (default 10000)"
                            );
                            System.out.println("  --help                       Show this help message");
                            System.out.println("  --test                       Run in test mode (preconfigured for testing)");
                            System.out.println("  --verify-runtime             Test native libraries and SQLite offline");
                            System.out.println(
                                "  --verify-storage             Verify an offline probe database under APP_DATA_DIR"
                            );
                            System.exit(0);
                            break;
                        }
                    case "--verify-storage":
                        verifyRuntime();
                        try (
                            org.ngengine.nostrads.delegate.storage.sqlite.Database db = new org.ngengine.nostrads.delegate.storage.sqlite.Database(
                                Path.of(System.getenv().getOrDefault("APP_DATA_DIR", ".")).resolve("runtime-check.sqlite"),
                                "offline-probe"
                            )
                        ) {
                            db.verify();
                        }
                        System.exit(0);
                        break;
                    case "--verify-runtime":
                        {
                            verifyRuntime();
                            System.exit(0);
                            break;
                        }
                    default:
                        throw new IllegalArgumentException("Unknown option");
                }
            } catch (Exception error) {
                throw new IllegalArgumentException("Invalid delegate option at argument " + i);
            }
        }
    }

    private static String optionName(String flag) {
        String[] parts = flag.substring(2).split("-");
        StringBuilder key = new StringBuilder(parts[0]);
        for (int i = 1; i < parts.length; i++) key
            .append(Character.toUpperCase(parts[i].charAt(0)))
            .append(parts[i].substring(1));
        return key.toString();
    }

    static void verifyRuntime() throws Exception {
        SaferAlloc.ensureLoaded();
        ByteBuffer buffer = SaferAlloc.malloc(32);
        try {
            if (!buffer.isDirect() || buffer.capacity() < 32) {
                throw new IllegalStateException("Safe allocator returned an invalid buffer");
            }
            buffer.putLong(0, 0x4e4f535452414453L);
            if (buffer.getLong(0) != 0x4e4f535452414453L) {
                throw new IllegalStateException("Safe allocator memory verification failed");
            }
        } finally {
            SaferAlloc.free(buffer);
        }
        org.ngengine.nostrads.delegate.storage.sqlite.Database.verifyRuntime(
            Path.of(System.getenv().getOrDefault("APP_DATA_DIR", "."))
        );
        System.out.println("Native allocator and SQLite WAL verified successfully.");
    }
}
