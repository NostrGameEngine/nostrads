import assert from 'node:assert/strict';
import {signEvent} from '../../nostrads-bindings4js/scripts/sync-demo.mjs';

const key = n => Buffer.from(n.toString(16).padStart(64, '0'), 'hex');
const now = Math.floor(Date.now() / 1000) - 5;
const sign = (n, kind, tags, content = '', created_at = now) => signEvent({kind, tags, content, created_at}, key(n));
const delegate = sign(1, 0, []).pubkey;
const moderator = sign(2, 0, []).pubkey;
const bid = sign(3, 30100, [
    ['k', 'click'], ['m', 'text/plain'], ['d', 'placement-test'], ['s', '256x256'], ['S', '1:1'],
    ['f', 'BTC1_000'], ['D', delegate], ['expiration', String(now + 600)]
], JSON.stringify({
    payload: 'Example ad', description: 'Example', link: 'https://example.com/', bid: 1000,
    hold_time: 60, max_payouts: 10, payout_reset_interval: 3600
}));
const label = (n, value, time = now) => sign(n, 1985, [
    ['e', '0'.repeat(64)], ['e', bid.id], ['L', 'example.spam'], ['l', value, 'example.spam']
], '', time);
const clear = label(2, 'clear');

async function run(runtime, name, labels, expected, enabled = true, options = {}, extraTags = []) {
    const page = await runtime.browser.newPage();
    const {imageUrl, allowedImageOrigins, nextPage, ...placement} = options;
    const candidate = imageUrl
        ? sign(3, 30100, bid.tags.map(tag => tag[0] === 'm' ? ['m', 'image/png'] : tag),
            JSON.stringify({...JSON.parse(bid.content), payload: imageUrl}))
        : extraTags.length ? sign(3, 30100, [...bid.tags, ...extraTags], bid.content) : bid;
    const bidQueries = [];
    const queries = [];
    const offers = [];
    const errors = [];
    page.on('pageerror', e => errors.push(e.message));
    await page.routeWebSocket(/.*/, socket => {
        socket.onMessage(message => {
            const [type, id, ...filters] = JSON.parse(String(message));
            const send = (...args) => socket.send(JSON.stringify(args));
            if (type === 'REQ') {
                for (const filter of filters) {
                    if (filter.kinds?.includes(30100)) {
                        bidQueries.push(filter);
                        if (nextPage && filter.until < candidate.created_at) {
                            send('EVENT', id, nextPage);
                        } else {
                            send('EVENT', id, candidate);
                        }
                    }
                    if (filter.kinds?.includes(1985)) {
                        queries.push(filter);
                        for (const event of labels) send('EVENT', id, event);
                    }
                }
                send('EOSE', id);
            } else if (type === 'EVENT') {
                if (id.kind === 30101) offers.push(id);
                send('OK', id.id, true, '');
            }
        });
    });
    try {
        await page.route('**/fixture.html', r => r.fulfill({ contentType: 'text/html', body: '<!DOCTYPE html><title>Placement</title>' }));
        await page.goto(runtime.base + '/fixture.html');
        await page.evaluate(async ({moderator, enabled, app, options, allowedImageOrigins}) => {
            const {default: api} = await import('/src/console/nostr-ads.js');
            const client = api.newDisplayClient(['wss://relay.example.org'], api.generatePrivateKey(), () => {}, allowedImageOrigins);
            const slot = {
                appKey: app, priceSlot: 'BTC1_000', width: 256, height: 256,
                mimeTypes: ['text/plain'], languages: [], category: [], advertisersWhitelist: [],
                ...options,
                ...(enabled ? {moderatorKey: moderator, moderatorRules: ['example.spam=clear']} : {})
            };
            await client.registerAdspace(slot);
            window.outcome = '';
            client.loadAd(slot, () => {}).catch(error => { window.outcome = String(error); });
        }, {moderator, enabled, app: bid.pubkey, options: placement, allowedImageOrigins});
        let outcome = '';
        for (let i = 0; i < 250 && !offers.length && !errors.length; i++) {
            await page.waitForTimeout(100);
            outcome = await page.evaluate(() => window.outcome);
            if (outcome) break;
        }
        assert.deepEqual(errors, [], name);
        assert(bidQueries.length > 0, name + ': no bid query');
        for (const filter of bidQueries) {
            assert.deepEqual(filter['#t']?.sort(), options.requireCategory ? options.category.slice().sort() : undefined);
            assert.deepEqual(filter['#l']?.sort(), options.languages?.slice().sort());
        }
        assert.equal(offers.length, expected ? 1 : 0, name + ': ' + outcome);
        if (nextPage) {
            assert(bidQueries.some(filter => filter.until < candidate.created_at), 'did not advance the relay query');
            assert(offers[0].tags.some(tag => tag[0] === 'd' && tag[1] === nextPage.id), 'did not select the older ad');
        }
        assert.equal(queries.length > 0, enabled, name + ': ' + outcome);
        if (enabled) {
            assert.deepEqual(queries[0].authors, [moderator]);
            assert.deepEqual(queries[0]['#e'], [bid.id]);
            assert.deepEqual(queries[0]['#L'], ['example.spam']);
            assert(!queries[0]['#l']);
        }
        if (!expected) assert.match(outcome, /No ads available/i, name);
        console.log('Passed:', name);
    } finally { await page.close(); }
}

export async function testModeration(runtime) {
    const image = {mimeTypes: ['image/png'], imageUrl: 'https://image.nostr.build/ad.png'};
    const other = {...image, imageUrl: 'https://other.example/ad.png'};
    const custom = {allowedImageOrigins: ['https://other.example']};
    await run(runtime, 'default image origin', [], true, false, image);
    await run(runtime, 'unlisted image', [], false, false, other);
    const nextPage = sign(3, 30100, bid.tags.map(tag => tag[0] === 'd' ? ['d', 'older'] : tag), bid.content, now - 60);
    await run(runtime, 'advance past unsupported images', [], true, false,
        {...other, mimeTypes: ['text/plain', 'image/png'], nextPage});
    await run(runtime, 'custom image origin', [], true, false, {...other, ...custom});
    await run(runtime, 'custom list replaces defaults', [], false, false, {...image, ...custom});
    await run(runtime, 'empty list skips image bids', [], false, false, {...image, allowedImageOrigins: []});
    await run(runtime, 'empty list accepts text', [], true, false, {allowedImageOrigins: []});
    await run(runtime, 'disabled sends no label query', [], true, false);
    await run(runtime, 'batch includes the exact bid', [clear], true);
    await run(runtime, 'missing label', [], false);
    await run(runtime, 'wrong signer', [label(1, 'clear')], false);
    await run(runtime, 'different event', [sign(2, 1985, [
        ['e', 'b'.repeat(64)], ['L', 'example.spam'], ['l', 'clear', 'example.spam']
    ])], false);
    await run(runtime, 'later unknown value', [clear, label(2, 'uncertain', now + 1)], false);
    await run(runtime, 'different viewer', [], false, false, {}, [['p', moderator]]);
    await run(runtime, 'different application', [], false, false, {}, [['y', moderator]]);
    await run(runtime, 'matching application', [], true, false, {}, [['y', bid.pubkey]]);
    const category = ['150', '680'];
    const required = {category, requireCategory: true};
    await run(runtime, 'priority allows other categories', [], true, false, {category}, [['t', '179']]);
    await run(runtime, 'only selected excludes other categories', [], false, false, required, [['t', '179']]);
    await run(runtime, 'only selected excludes uncategorized ads', [], false, false, required);
    await run(runtime, 'one selected category and language', [], true, false,
        {...required, languages: ['it', 'en']}, [['l', 'en'], ['t', '680']]);
    await run(runtime, 'wrong language', [], false, false, {languages: ['it', 'en']}, [['l', 'fr']]);
}
