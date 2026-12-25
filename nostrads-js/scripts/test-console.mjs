import assert from 'node:assert/strict';
import { mkdir, readFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import { bech32 } from '../../nostrads-bindings4js/node_modules/@scure/base/lib/esm/index.js';
import { schnorr } from '../../nostrads-bindings4js/node_modules/@noble/curves/esm/secp256k1.js';
import { signEvent } from '../../nostrads-bindings4js/scripts/sync-demo.mjs';
import { browserRuntime, moduleRoot } from './browser-runtime.mjs';

const runtime = await browserRuntime();
const key = Uint8Array.from({ length: 32 }, (_, index) => (index === 31 ? 1 : 0));
const pubkey = Buffer.from(schnorr.getPublicKey(key)).toString('hex');
const nsec = bech32.encode('nsec', bech32.toWords(key));
// Public NIP-49 interoperability vector, from the Nostr specification.
const encrypted =
    'ncryptsec1qgg9947rlpvqu76pj5ecreduf9jxhselq2nae2kghhvd5g7dgjtcxfqtd67p9m0w57lspw8gsq6yphnm8623nsl8xn9j4jdzz84zm3frztj3z7s35vpzmqf6ksu8r89qk5z2zxfmu5gv8th8wclt0h4p';
const unlockedPubkey = Buffer.from(
    schnorr.getPublicKey(Buffer.from('3501454135014541350145413501453fefb02227e449e57cf4d3a3ce05378683', 'hex'))
).toString('hex');
const now = Math.floor(Date.now() / 1000);
const fixture = signEvent(
    {
        kind: 30100,
        created_at: now,
        tags: [
            ['d', 'console-test'],
            ['m', 'text/plain'],
            ['k', 'interaction'],
            ['s', '480x60'],
            ['expiration', String(now + 86400)],
        ],
        content: JSON.stringify({
            description: 'Console campaign fixture',
            payload: 'Independent test creative',
            link: 'https://example.com',
            bid: 1000,
            call_to_action: 'Open',
        }),
    },
    key
);
const imageUrl = 'https://blossom.band/' + 'a'.repeat(64) + '.png';
const imageFixture = signEvent(
    {
        kind: 30100,
        created_at: now,
        tags: [
            ['d', 'console-image-test'],
            ['m', 'image/png'],
            ['k', 'interaction'],
            ['s', '256x256'],
            ['expiration', String(now + 86400)],
        ],
        content: JSON.stringify({
            description: 'Image campaign fixture',
            payload: imageUrl,
            link: 'https://example.com',
            bid: 2000,
            call_to_action: 'Open',
        }),
    },
    key
);
const mixedCreative = signEvent({
    ...fixture,
    tags: [
        ['d', 'text-sibling'], ['campaign', imageFixture.id, 'Image campaign fixture'],
        ...fixture.tags.slice(1)
    ],
}, key);
let includeSibling = false;
let holdEndOfStream = true;
const heldResponses = [];
const errors = [];
try {
    const context = await runtime.browser.newContext({ viewport: { width: 1440, height: 1000 } });
    const page = await context.newPage();
    page.on('pageerror', (error) => errors.push(error.message));
    const deliveryUrl = imageUrl.replace('https://blossom.band/', 'https://image.nostr.build/resp/orig/');
    await context.route(imageUrl, route => route.abort());
    await context.route(deliveryUrl, async (route) =>
        route.fulfill({
            contentType: 'image/png',
            headers: { 'Access-Control-Allow-Origin': '*' },
            body: await readFile(resolve(moduleRoot, 'src/imgs/mark.png')),
        })
    );
    await context.routeWebSocket(/.*/, (socket) =>
        socket.onMessage((message) => {
            const [type, id, filter] = JSON.parse(String(message));
            if (type === 'REQ') {
                if (filter.kinds?.includes(30100) && filter.authors?.includes(pubkey)) {
                    socket.send(JSON.stringify(['EVENT', id, fixture]));
                    socket.send(JSON.stringify(['EVENT', id, imageFixture]));
                    if (includeSibling) socket.send(JSON.stringify(['EVENT', id, mixedCreative]));
                    if (holdEndOfStream) {
                        heldResponses.push(() => socket.send(JSON.stringify(['EOSE', id])));
                        return;
                    }
                }
                socket.send(JSON.stringify(['EOSE', id]));
            } else if (type === 'EVENT') socket.send(JSON.stringify(['OK', id.id, true, '']));
        })
    );
    await page.goto(runtime.base + '/src/console/');
    await page.locator('#login').click();
    await page.locator('#auth-submit').click();
    assert.match(await page.locator('#auth-status').textContent(), /No NIP-07/);
    await page.locator('[data-method="nsec"]').click();
    await page.locator('#nsec-key').fill(nsec);
    await page.locator('#auth-submit').click();
    await page.waitForFunction(() => document.querySelector('#logout').hidden === false);
    assert.equal(
        await page.evaluate(async () => (await import('/src/console/components/session.js')).getSession().pubkey),
        pubkey
    );
    // Show signed bids on a cold start without waiting for the slowest relay.
    await page.locator('.campaign-row').first().waitFor({timeout:3000});
    assert(heldResponses.length > 0);
    assert(await page.locator('#refresh').isDisabled());
    assert(await page.locator('[data-action="pause"]').first().isDisabled());
    assert(await page.locator('[data-action="preview"]').first().isEnabled());
    holdEndOfStream = false;
    for (const finish of heldResponses) finish();
    await page.locator('#refresh:enabled').waitFor();
    assert.equal(await page.locator('#published-count').textContent(), '2');
    await page.waitForFunction(() => document.querySelector('.campaign-thumb img')?.naturalWidth > 0);
    assert.match(await page.locator('.campaign-thumb img').first().getAttribute('src'), /^blob:/);
    assert.equal(
        await page.locator('.campaign-thumb .nostr-ddspace-call-to-action').count(),
        0,
        'campaign thumbnails rendered an ad action overlay'
    );

    const pictureRow = page.locator('.campaign-line').filter({hasText:'Image campaign fixture'});
    const dashboardUrl = page.url();
    await pictureRow.getByRole('button',{name:'Preview creative'}).click();
    await page.waitForFunction(()=>document.querySelector('dialog[open] [data-field="preview"]')?.style.backgroundImage.includes('blob:'));
    await page.locator('dialog[open] [data-field="preview"]').click();
    assert.equal(context.pages().length,1);
    await page.keyboard.press('Escape');
    await page.locator('.creative-preview-dialog').waitFor({state:'detached'});
    assert.equal(page.url(),dashboardUrl);
    await pictureRow.getByRole('button', {name:'Edit campaign'}).click();
    await page.waitForFunction(() => document.querySelectorAll('#adForm .choices').length === 2);
    assert.equal(
        await page.locator('#payloadImage').evaluate((input) => input.files.length),
        0,
        'existing image was unnecessarily downloaded into a file input'
    );
    await page.locator('#open-preview').click();
    await page.waitForFunction(() =>
        document.querySelector('#preview').style.backgroundImage.includes('blob:')
    );
    assert((await page.locator('.creative-preview-dialog').boundingBox()).width >= 800, 'preview dialog is too small');
    await page.getByRole('button', { name: 'Close ad preview', exact: true }).click();
    await page.locator('.duplicate-creative').click();
    const duplicate = page.locator('.creative').nth(1);
    await duplicate.locator('[data-field="existing-image-note"]').waitFor();
    assert.equal(await duplicate.locator('[data-field="payloadImage"]').getAttribute('data-existing-image-url'), imageUrl);
    assert.equal(await duplicate.locator('[name="nwc"]').inputValue(), '');
    assert.equal(await duplicate.locator('[data-field="payloadImage"]').isEnabled(), true);
    await page.locator('#campaigns-nav').click();
    await page.waitForFunction(() => document.querySelectorAll('.campaign-row').length === 2);
    await page.locator('#campaign-search').fill('no-such-campaign');
    assert.equal(await page.locator('.campaign-row').count(), 0);
    await page.locator('#campaign-search').fill('');
    await page.locator('#format-filter').selectOption('image');
    assert.equal(await page.locator('.campaign-row').count(), 1);
    await page.locator('#format-filter').selectOption('all');
    // A legacy bid may exist only on this device. It has neither a campaign
    // tag nor a private draft, and there is no wallet to unlock.
    const legacy = signEvent({
        kind:30100, created_at:now - 100, tags:[['d','local-only'], ...fixture.tags.slice(1)],
        content:JSON.stringify({...JSON.parse(fixture.content), description:'Local copy'})
    }, key);
    await page.evaluate(async bid => (await import('/src/console/components/adstore.js')).saveAd(bid), legacy);
    await page.locator('#refresh').click();
    await page.locator('#refresh:enabled').waitFor();
    await page.locator('.campaign-line').filter({hasText:'Local copy'}).getByRole('button',{name:'Edit campaign'}).click();
    await page.locator('[name="description"]').fill('Edited local copy', {timeout:3000});
    assert.equal(await page.locator('#payloadText').inputValue(), 'Independent test creative');
    assert(await page.locator('#toggle-campaign').isHidden());
    assert(await page.locator('#save-campaign').isEnabled());
    await page.evaluate(async id => (await import('/src/console/components/adstore.js')).deleteAd(id), legacy.id);
    await page.locator('#campaigns-nav').click();
    await page.locator('#refresh:enabled').waitFor();
    includeSibling = true;
    await page.locator('#refresh').click();
    await page.locator('#refresh:enabled').waitFor();
    await page.locator('.campaign-toggle').click();
    assert.equal(await page.locator('#campaign-count').textContent(), '2', 'unrelated ads with the same description merged');
    assert.equal(await page.locator('.campaign-variants .campaign-row').count(), 2);
    await page.locator('#format-filter').selectOption('image');
    assert.equal(await page.locator('.campaign-variants .campaign-row').count(), 1);
    assert.equal(await page.locator('.campaign-variants .campaign-thumb img').count(), 1);
    await page.locator('#format-filter').selectOption('all');
    const qaDir = resolve(moduleRoot, 'build/qa');
    await mkdir(qaDir, { recursive: true });
    assert.equal(await page.locator('.campaign-columns > span').last().textContent(), '');
    assert.equal(await page.locator('.campaign-variants button.campaign-row, .row-arrow').count(),0);
    assert(await page.locator('.campaign-tools button').evaluateAll(buttons =>
        buttons.every(button => !button.textContent && button.querySelector('svg') &&
            button.title && button.title === button.getAttribute('aria-label'))));
    for (const width of [1440, 1151, 1150, 1024, 900, 801, 800, 768, 621, 620, 560, 430, 401, 400, 390, 360, 320]) {
        await page.setViewportSize({ width, height: 1000 });
        assert(
            await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth),
            `dashboard overflow at ${width}`
        );
        assert(await page.evaluate(() => {
            const heading = document.querySelector('.campaign-columns').getBoundingClientRect();
            const list = document.querySelector('#campaign-list').getBoundingClientRect();
            if (heading.width && Math.abs(heading.right - list.right) > 1) return false;
            return Array.from(document.querySelectorAll('.campaign-line')).every(line => {
                const controls = line.querySelector('.campaign-tools').getBoundingClientRect();
                const data = line.querySelector('.campaign-row').getBoundingClientRect();
                const buttons = Array.from(line.querySelectorAll('.campaign-tools button'));
                if (!data.width) return true;
                const headings = document.querySelectorAll('.campaign-columns > span');
                const cells = line.querySelector('.campaign-row').children;
                if (heading.width && !Array.from(cells).every((cell,i) =>
                    Math.abs(cell.getBoundingClientRect().left - headings[i].getBoundingClientRect().left) <= 1)) return false;
                return controls.right <= list.right && controls.left >= data.right && buttons.every(button => {
                    const icon = button.getBoundingClientRect();
                    return icon.left >= controls.left && icon.right <= controls.right &&
                        Math.abs(icon.top + icon.height / 2 - data.top - data.height / 2) <= 1;
                });
            });
        }), `action column is misaligned at ${width}`);
        await page.screenshot({ path: resolve(qaDir, `console-dashboard-${width}.png`), fullPage: true });
    }
    await page.setViewportSize({ width: 1440, height: 1000 });
    await page.locator('.campaign-variants .add-creative').click();
    await page.waitForFunction(() => document.querySelectorAll('#adForm .choices').length === 2);
    assert.equal(await page.locator('#campaign-name').inputValue(), 'Image campaign fixture');
    assert.equal(await page.locator('#existing-image-note').isVisible(), false);
    assert.equal(await page.locator('#payloadText').inputValue(), '');
    assert.equal(await page.locator('#nwc').inputValue(), '');
    const addRoute = new URL(page.url()).hash;
    await page.locator('#campaigns-nav').click();
    await page.locator('#createNew').click();
    await page.waitForFunction(() => document.querySelectorAll('#adForm .choices').length === 2);
    assert.equal(await page.locator('#maxRoutingFeeMsats').inputValue(), '10');
    assert.equal(
        await page.evaluate(async () => (await import('/src/console/components/session.js')).getSession().pubkey),
        pubkey,
        'navigation lost the signer'
    );
    await page.locator('input[name="nwc"]').fill('nostr+walletconnect://must-be-cleared');
    const drafts = page.locator('#creative-list > .creative');
    await page.locator('#payloadImage').setInputFiles({
        name: 'draft.png', mimeType: 'image/png', buffer: await readFile(resolve(moduleRoot, 'src/imgs/mark.png'))
    });
    await page.locator('.duplicate-creative').click();
    await drafts.nth(1).locator('#creative-1-nwc').waitFor();
    assert.equal(await drafts.nth(1).locator('[name="nwc"]').inputValue(), 'nostr+walletconnect://must-be-cleared');
    assert.equal(await drafts.nth(1).locator('[data-field="payloadImage"]').evaluate(el=>el.files[0].name), 'draft.png');
    await drafts.nth(1).locator('.remove-creative').click();
    await page.locator('#add-creative').click();
    await drafts.nth(1).locator('[name="nwc"]').waitFor();
    assert.equal(await drafts.nth(1).locator('[name="nwc"]').inputValue(), '', 'copied another creative’s wallet');
    assert.equal(await drafts.nth(0).locator('[name="nwc"]').inputValue(), 'nostr+walletconnect://must-be-cleared');
    const delegate = await drafts.nth(0).locator('[name="delegate"]').inputValue();
    await drafts.nth(1).locator('[name="delegate"]').fill(pubkey);
    assert.equal(await drafts.nth(0).locator('[name="delegate"]').inputValue(), delegate);
    const storage = await page.evaluate(() =>
        JSON.stringify({ local: { ...localStorage }, session: { ...sessionStorage } })
    );
    assert(!storage.includes('must-be-cleared'), 'wallet connection entered browser storage');
    assert.equal(
        JSON.parse(JSON.parse(await page.evaluate(() => localStorage.getItem('nostrads:account:v1'))).state).key,
        Buffer.from(key).toString('hex'),
        'the signing key was not remembered'
    );
    await page.reload();
    await page.waitForFunction(() => !document.querySelector('#logout').hidden);
    assert.equal(
        await page.evaluate(async () => (await import('/src/console/components/session.js')).getSession().pubkey),
        pubkey,
        'reload did not restore the account'
    );
    const auth = await page.evaluate(async () => {
        const session = await import('/src/console/components/session.js');
        window.staleClient = session.createClient([], []);
        return session.getSession().auth;
    });
    await page.locator('#logout').click();
    assert.equal(await page.evaluate(() => localStorage.getItem('nostrads:account:v1')), null);
    await page.waitForFunction(() => !document.querySelector('#adForm'));
    assert.equal(
        await page.evaluate(async () => (await import('/src/console/components/session.js')).getSession()),
        null
    );
    const rejected = await page.evaluate(async (auth) => {
        const { default: ads } = await import('/src/console/nostr-ads.js');
        const client = ads.newAdvertiserClient([], auth, []);
        try {
            await client.getPublicKey();
            return false;
        } catch (_) {
            return true;
        } finally {
            client.close();
        }
    }, auth);
    assert(rejected, 'ended session still created an authenticated client');
    for (const [value, expectedPubkey] of [
        [Buffer.from(key).toString('hex'), pubkey],
        ['  3501454135014541350145413501453FEFB02227E449E57CF4D3A3CE05378683  ', unlockedPubkey],
    ]) {
        await page.locator('#login').click();
        await page.locator('[data-method="nsec"]').click();
        await page.locator('#nsec-key').fill(value);
        await page.locator('#auth-submit').click();
        await page.waitForFunction(() => !document.querySelector('#logout').hidden);
        assert.equal(
            await page.evaluate(async () => (await import('/src/console/components/session.js')).getSession().pubkey),
            expectedPubkey,
            'hex login derived a different identity'
        );
        const stored = await page.evaluate(() =>
            JSON.stringify({ local: { ...localStorage }, session: { ...sessionStorage } })
        );
        assert(stored.includes('nostrads:account:v1'), 'hex login was not remembered');
        await page.locator('#logout').click();
    }
    await page.locator('#login').click();
    await page.locator('[data-method="nsec"]').click();
    for (const invalid of ['0'.repeat(64), 'f'.repeat(64), '1'.repeat(63), '1'.repeat(65), 'g'.repeat(64)]) {
        await page.locator('#nsec-key').fill(invalid);
        await page.locator('#auth-submit').click();
        await page.waitForFunction(() =>
            /Could not log in|Enter a valid/.test(document.querySelector('#auth-status').textContent)
        );
        assert.equal(
            await page.evaluate(async () => (await import('/src/console/components/session.js')).getSession()),
            null
        );
    }
    await page.locator('#auth-close').click();
    await page.locator('#login').click();
    await page.locator('[data-method="ncryptsec"]').click();
    await page.locator('#encrypted-key').fill(encrypted);
    await page.locator('#key-password').fill('wrong');
    await page.locator('#auth-submit').click();
    await page.waitForFunction(
        () => document.querySelector('#auth-status').textContent.includes('Could not unlock'),
        null,
        { timeout: 45000 }
    );
    assert.equal(await page.locator('#key-password').inputValue(), '');
    await page.locator('#encrypted-key').fill(encrypted);
    await page.locator('#key-password').fill('nostr');
    await page.locator('#auth-submit').click();
    await page.waitForFunction(() => document.querySelector('#logout').hidden === false, null, { timeout: 45000 });
    assert.equal(
        await page.evaluate(async () => (await import('/src/console/components/session.js')).getSession().pubkey),
        unlockedPubkey,
        'NIP-49 vector mismatch'
    );
    const remembered = JSON.parse(await page.evaluate(() => localStorage.getItem('nostrads:account:v1')));
    const rememberedState = JSON.parse(remembered.state);
    assert.equal(rememberedState.encryptedKey, encrypted);
    assert(!('key' in rememberedState) && !('password' in rememberedState), 'plaintext key or password was saved');
    await page.reload();
    await page.waitForFunction(() => document.querySelector('#auth-dialog').open);
    assert.equal(await page.locator('#encrypted-key').inputValue(), encrypted);
    assert.equal(await page.locator('#logout').isHidden(), true);
    await page.locator('#key-password').fill('nostr');
    await page.locator('#auth-submit').click();
    await page.waitForFunction(() => !document.querySelector('#logout').hidden, null, { timeout: 45000 });
    assert.equal(await page.evaluate(async () => (await import('/src/console/components/session.js')).getSession().pubkey), unlockedPubkey);
    const secondTab = await page.context().newPage();
    await secondTab.goto(runtime.base + '/src/console/');
    await secondTab.waitForFunction(() => document.querySelector('#auth-dialog').open);
    await secondTab.locator('#key-password').fill('nostr');
    await secondTab.locator('#auth-submit').click();
    await secondTab.waitForFunction(() => !document.querySelector('#logout').hidden, null, { timeout: 45000 });
    await page.locator('#logout').click();
    await secondTab.waitForFunction(() => document.querySelector('#logout').hidden);
    assert.equal(
        await secondTab.evaluate(async () => (await import('/src/console/components/session.js')).getSession()),
        null,
        'logout left another tab authenticated'
    );
    await secondTab.close();
    await page.reload();
    await page.locator('#login:not([disabled])').waitFor();
    assert(await page.locator('#logout').isHidden(), 'logged out account returned after reload');
    await page.evaluate(() => localStorage.setItem('nostrads:account:v1', '{broken'));
    await page.reload();
    await page.waitForFunction(() => localStorage.getItem('nostrads:account:v1') === null);
    await page.goto(runtime.base + '/src/console/edit/');
    await page.waitForURL('**/console/#new');
    await page.locator('#editor-login').waitFor();
    assert.equal(await page.locator('#adForm').count(), 0, 'a guest could open the campaign editor');
    await page.goto(runtime.base + '/src/console/' + addRoute);
    await page.locator('#editor-login').waitFor();
    assert.equal(await page.locator('#adForm').count(), 0, 'a guest could add creatives');
    await page.goto(runtime.base + '/src/console/#new');
    await page.addInitScript((pubkey) => {
        window.nostr = { getPublicKey: async () => pubkey };
    }, pubkey);
    await page.evaluate((pubkey) => { window.nostr = { getPublicKey: async () => pubkey }; }, pubkey);
    await page.locator('#editor-login').click();
    await page.locator('#auth-submit').click();
    await page.waitForFunction(() => !document.querySelector('#logout').hidden);
    await page.waitForFunction(() => document.querySelectorAll('#adForm .choices').length === 2);
    assert.equal(
        await page.evaluate(async () => (await import('/src/console/components/session.js')).getSession().method),
        'extension'
    );
    await page.reload();
    await page.waitForFunction(() => !document.querySelector('#logout').hidden);
    assert.equal(
        await page.evaluate(async () => (await import('/src/console/components/session.js')).getSession().pubkey),
        pubkey,
        'browser extension account was not restored'
    );
    const savedExtension = await page.evaluate(() => JSON.parse(localStorage.getItem('nostrads:account:v1')));
    assert.deepEqual(JSON.parse(savedExtension.state), { method: 'extension' }, 'extension stored signing material');
    await page.addInitScript((other) => { window.nostr = { getPublicKey: async () => other }; }, unlockedPubkey);
    await page.reload();
    await page.waitForFunction(() => localStorage.getItem('nostrads:account:v1') === null);
    assert(await page.locator('#logout').isHidden(), 'restoration silently switched extension accounts');
    await page.evaluate(async (saved) => {
        window.nostr = { getPublicKey: () => new Promise((resolve) => { window.finishRestore = () => resolve(saved.pubkey); }) };
        localStorage.setItem('nostrads:account:v1', JSON.stringify(saved));
        window.restoring = (await import('/src/console/components/session.js')).restoreSession();
    }, savedExtension);
    await page.waitForFunction(() => typeof window.finishRestore === 'function');
    await page.evaluate(async () => {
        // Another tab can remove the account before this tab receives its storage event.
        localStorage.removeItem('nostrads:account:v1');
        window.finishRestore();
        await window.restoring;
    });
    assert.equal(
        await page.evaluate(async () => (await import('/src/console/components/session.js')).getSession()),
        null,
        'an in-flight restore resurrected a removed account'
    );
    assert.equal(await page.evaluate(() => localStorage.getItem('nostrads:account:v1')), null);
    assert.deepEqual(errors, []);
    console.log(
        'Console: key login, NIP-49 interoperability, campaign filtering, persistent accounts, cross-tab logout and responsive layout passed.'
    );
} finally {
    await runtime.close();
}
