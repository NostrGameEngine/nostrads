import {sha256} from '@noble/hashes/sha256.js';

// The signed NIP-01 payload is fixed apart from its NIP-13 nonce. Yield between
// batches so the page remains interactive and never pass a signing key here.
export async function bidNonce(payload, bits, progress = () => {}) {
    if (!Number.isInteger(bits) || bits < 1 || bits > 22) throw new Error('Invalid bid difficulty');
    const encoder = new TextEncoder();
    const tag = ['nonce', '', String(bits)];
    payload[4].push(tag);
    const mask = 1 << (24 - bits);
    let attempts = 0;
    for (;;) {
        const start = performance.now();
        do {
            tag[1] = String(attempts++);
            const id = sha256(encoder.encode(JSON.stringify(payload)));
            if (((id[0] << 16) | (id[1] << 8) | id[2]) < mask) {
                progress(attempts, true);
                return tag[1];
            }
        } while (performance.now() - start < 12);
        progress(attempts, false);
        await new Promise(resolve => setTimeout(resolve, 0));
    }
}
