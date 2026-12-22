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

package org.ngengine.nostrads.client.services.display;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.ngengine.nostr4j.NostrFilter;
import org.ngengine.nostr4j.NostrPool;
import org.ngengine.nostr4j.event.NostrEvent;
import org.ngengine.nostr4j.event.SignedNostrEvent;
import org.ngengine.nostr4j.keypair.NostrPublicKey;
import org.ngengine.nostrads.protocol.AdBidEvent;
import org.ngengine.platform.AsyncTask;

/**
 * Selects ads by signed NIP-32 labels on the exact bid revision.
 * Each namespace is required. Values within one namespace are alternatives.
 */
public final class ModerationLabels {

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:/-]{0,159}");
    private final NostrPublicKey moderator;
    private final Map<String, Set<String>> allowed = new HashMap<>();

    /**
     * Rules have the form namespace=value. Matching is case-sensitive.
     */
    public ModerationLabels(NostrPublicKey moderator, Collection<String> rules) {
        this.moderator = Objects.requireNonNull(moderator);
        if (rules.isEmpty() || rules.size() > 128) {
            throw new IllegalArgumentException("Select between one and 128 moderation rules");
        }
        for (String rule : rules) {
            String[] parts = rule.split("=", -1);
            if (parts.length != 2 || !TOKEN.matcher(parts[0]).matches() || !TOKEN.matcher(parts[1]).matches()) {
                throw new IllegalArgumentException("Expected a moderation rule in the form namespace=value");
            }
            allowed.computeIfAbsent(parts[0], k -> new LinkedHashSet<>()).add(parts[1]);
        }
    }

    private NostrFilter labelsFor(String target) {
        return new NostrFilter()
            .withKind(1985)
            .withAuthor(moderator)
            .withTag("e", target)
            .withTag("L", allowed.keySet().toArray(new String[0]));
    }

    public static Function<AdBidEvent, AsyncTask<Boolean>> filter(
        NostrPool pool,
        NostrPublicKey moderator,
        Collection<String> rules
    ) {
        Objects.requireNonNull(pool);
        ModerationLabels policy = new ModerationLabels(moderator, rules);
        return bid ->
            pool
                .fetch(policy.labelsFor(bid.getId()), 256, true, Duration.ofSeconds(10))
                .then(labels -> labels.size() < 256 && policy.approves(bid.getId(), labels, Instant.now()));
    }

    /**
     * A disallowed or expired result wins a timestamp tie. Never revive an older
     * approval when a more recent label is present in the relay response.
     */
    public boolean approves(String target, Collection<SignedNostrEvent> labels, Instant now) {
        Map<String, Instant> newest = new HashMap<>();
        Set<String> approved = new LinkedHashSet<>();
        for (SignedNostrEvent label : labels) {
            try {
                if (
                    label.getKind() != 1985 ||
                    !moderator.equals(label.getPubkey()) ||
                    label.getCreatedAt().isAfter(now) ||
                    !label.getId().equals(NostrEvent.computeEventId(moderator.asHex(), label)) ||
                    !label.verify()
                ) continue;
                boolean targeted = false;
                for (List<String> row : label.getTagRows()) {
                    if (row.size() >= 2 && "e".equals(row.get(0)) && target.equals(row.get(1))) {
                        targeted = true;
                        break;
                    }
                }
                if (!targeted) continue;
                Instant created = label.getCreatedAt();
                boolean current = isCurrent(label, now);
                Map<String, Boolean> verdicts = new HashMap<>();
                Set<String> conflicts = new LinkedHashSet<>();
                for (List<String> row : label.getTagRows()) {
                    if (row.size() == 2 && "L".equals(row.get(0)) && allowed.containsKey(row.get(1))) {
                        verdicts.put(row.get(1), false);
                    }
                }
                for (List<String> row : label.getTagRows()) {
                    if (row.size() < 3 || !"l".equals(row.get(0))) continue;
                    String namespace = row.get(2);
                    if (verdicts.containsKey(namespace)) {
                        boolean accepted = allowed.get(namespace).contains(row.get(1));
                        verdicts.put(namespace, accepted && !conflicts.contains(namespace));
                        if (!accepted) conflicts.add(namespace);
                    }
                }
                for (Map.Entry<String, Boolean> verdict : verdicts.entrySet()) {
                    String namespace = verdict.getKey();
                    Instant previous = newest.get(namespace);
                    if (previous != null && previous.isAfter(created)) continue;
                    boolean positive = verdict.getValue() && current;
                    if (positive && !created.equals(previous)) approved.add(namespace);
                    if (!positive) approved.remove(namespace);
                    newest.put(namespace, created);
                }
            } catch (Exception malformed) {
                // A malformed or unauthentic event cannot grant approval.
            }
        }
        return approved.containsAll(allowed.keySet());
    }

    private static boolean isCurrent(SignedNostrEvent label, Instant now) {
        Collection<NostrEvent.TagValue> tags = label.getTag("expiration");
        if (tags == null || tags.isEmpty()) return true;
        if (tags.size() != 1 || tags.iterator().next().size() != 1) return false;
        try {
            return Long.parseLong(label.getFirstTagFirstValue("expiration")) > now.getEpochSecond();
        } catch (NumberFormatException invalid) {
            return false;
        }
    }
}
