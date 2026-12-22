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

import java.util.Arrays;
import org.ngengine.nostr4j.keypair.NostrPrivateKey;
import org.ngengine.nostr4j.keypair.NostrPublicKey;
import org.ngengine.nostrads.client.AdNetwork;
import org.ngengine.nostrads.client.services.display.ImageOrigins;
import org.ngengine.nostrads.types.AdShowCallback;
import org.ngengine.platform.NGEPlatform;
import org.ngengine.platform.teavm.TeaVMPlatform;
import org.teavm.jso.JSExport;
import org.teavm.jso.JSExportClasses;

@JSExportClasses(
    {
        AdShowCallback.class,
        AdvertiserClientWrapper.class,
        DisplayClientWrapper.class,
        SignerSession.class,
        ConsoleNetwork.class,
    }
)
public class NostrAdsModule {

    private static boolean platformInitialized = false;

    public static void initPlatform() {
        if (!platformInitialized) {
            NGEPlatform.set(new TeaVMPlatform());
            platformInitialized = true;
        }
    }

    @JSExport
    public static String[] defaultRelays() {
        return AdNetwork.DEFAULT_RELAYS.toArray(new String[0]);
    }

    @JSExport
    public static String[] defaultBlossomServers() {
        return AdNetwork.DEFAULT_BLOSSOM_SERVERS.toArray(new String[0]);
    }

    @JSExport
    public static String generatePrivateKey() {
        initPlatform();
        return NostrPrivateKey.generate().asHex();
    }

    @JSExport
    public static String getPublicKey(String privateKey) {
        initPlatform();
        return NostrPrivateKey.fromHex(privateKey).getPublicKey().asHex();
    }

    @JSExport
    public static String previewImageUrl(String payload, String author, String[] origins) {
        initPlatform();
        return new ImageOrigins(Arrays.asList(origins)).imageUrl(payload, NostrPublicKey.fromHex(author));
    }

    @JSExport
    public static String publicKeyToBech32(String publicKey) {
        initPlatform();
        return NostrPublicKey.fromHex(publicKey).asBech32();
    }
}
