import assert from 'node:assert/strict';
import {signEvent} from '../../nostrads-bindings4js/scripts/sync-demo.mjs';

const key = n => Buffer.from(n.toString(16).padStart(64, '0'), 'hex');
const now = Math.floor(Date.now() / 1000) - 5;
const sign = (n, kind, tags, content = '', created_at = now) => signEvent({kind, tags, content, created_at}, key(n));
const delegate = sign(1, 0, []).pubkey;
const moderator = sign(2, 0, []).pubkey;
const bid = sign(3, 30100, [
    ['k', 'interaction'], ['m', 'text/plain'], ['d', 'placement-test'], ['s', '256x256'], ['S', '1:1'],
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
    const {imageUrl, allowedImageOrigins, nextPage, competingBid, afterOffer, ...placement} = options;
    const candidate = imageUrl
        ? sign(3, 30100, bid.tags.map(tag => tag[0] === 'm' ? ['m', 'image/png'] : tag),
            JSON.stringify({...JSON.parse(bid.content), payload: imageUrl}))
        : extraTags.length ? sign(3, 30100, [...bid.tags, ...extraTags], bid.content) : bid;
    const bidQueries = [];
    const queries = [];
    const ratings = [];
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
                            if (competingBid) send('EVENT', id, competingBid);
                        }
                    }
                    if (filter.kinds?.includes(1985)) {
                        if (filter['#L']?.includes('org.ngengine.nostrads.performance')) ratings.push(filter);
                        else queries.push(filter);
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
        if (competingBid) {
            assert(offers[0].tags.some(tag => tag[0] === 'd' && tag[1] === competingBid.id), name);
            assert(ratings.some(f => f['#a']?.length === 2), 'creative lookup must be batched');
        }
        if (nextPage) {
            assert(bidQueries.some(filter => filter.until < candidate.created_at), 'did not advance the relay query');
            assert(offers[0].tags.some(tag => tag[0] === 'd' && tag[1] === nextPage.id), 'did not select the older ad');
        }
        if (expected || labels.some(event => event.tags.some(tag => tag[1] === 'org.ngengine.nostrads.performance'))) {
            assert(ratings.some(f => f['#a']?.includes('30100:' + candidate.pubkey + ':' + (nextPage ? 'older' : 'placement-test'))), name);
            assert(ratings.some(f => f['#p']?.includes(candidate.pubkey)), name);
            assert(ratings.every(f => f.authors.includes(delegate)), name);
        }
        assert.equal(queries.length > 0, enabled, name + ': ' + outcome);
        if (enabled) {
            assert.deepEqual(queries[0].authors, [moderator]);
            assert.deepEqual(queries[0]['#e'], [bid.id]);
            assert.deepEqual(queries[0]['#L'], ['example.spam']);
            assert(!queries[0]['#l']);
        }
        if (!expected) assert.match(outcome, /No ads available/i, name);
        if (afterOffer) await afterOffer(page, offers[0]);
        console.log('Passed:', name);
        return offers[0]?.pubkey;
    } finally { await page.close(); }
}

// All pages in this test share an origin. Each load uses a different viewer key.
async function testSharedHistory(runtime) {
    const browser = await runtime.browser.newContext();
    const local = {browser, base: runtime.base};
    try {
        const timeout = attempts => async (page, offer) => {
            const readHistory = () => page.evaluate(async () => {
                const state = await new Promise((resolve, reject) => {
                    const open = indexedDB.open('nge-vstore-nostrads-data-penaltyStore');
                    open.onerror = () => reject(open.error);
                    open.onsuccess = () => {
                        const db = open.result;
                        const read = db.transaction('files').objectStore('files').get('nostrads/ranking.json');
                        read.onsuccess = () => resolve(read.result);
                        read.onerror = () => reject(read.error);
                        db.close();
                    };
                });
                return state ? JSON.parse(new TextDecoder().decode(state)) : null;
            });
            for (let i = 0; i < 100; i++) {
                const state = await readHistory();
                if (state?.delegates?.[delegate]?.misses >= attempts - 0.01) {
                    const snapshot = JSON.stringify(state);
                    assert(!snapshot.includes(offer.pubkey), 'viewer key in history');
                    assert(!snapshot.includes(offer.id), 'offer ID in history');
                    return;
                }
                await page.waitForTimeout(150);
            }
            assert.fail('Missing shared reservation history for attempt ' + attempts);
        };
        const viewers = await Promise.all([1, 2].map(n =>
            run(local, 'shared history, tab ' + n, [], true, false, {afterOffer: timeout(2)})));
        viewers.push(await run(local, 'third unanswered reservation', [], true, false, {afterOffer: timeout(3)}));
        assert.equal(new Set(viewers).size, 3);
        await run(local, 'temporary pause survives viewer key rotation', [], false, false);
    } finally { await browser.close(); }
}

export async function testModeration(runtime) {
    await testSharedHistory(runtime);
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
    await run(runtime, 'disabled sends no moderation query', [], true, false);
    const performance = (key, target) => sign(key, 1985, [
        ['L', 'org.ngengine.nostrads.performance'], ['l', '0', 'org.ngengine.nostrads.performance'],
        ['sample', '5000'], ['expiration', String(now + 1200)], target
    ]);
    const address = ['a', '30100:' + bid.pubkey + ':placement-test'];
    await run(runtime, 'low creative score prevents any offer', [performance(1, address)], false, false);
    await run(runtime, 'low advertiser score prevents any offer', [performance(1, ['p', bid.pubkey])], false, false);
    await run(runtime, 'wrong delegate cannot suppress a bid', [performance(2, address)], true, false);
    const competingBid = sign(3, 30100, bid.tags.map(tag => tag[0] === 'd' ? ['d', 'sibling'] : tag), bid.content);
    const strong = sign(1, 1985, [
        ['L', 'org.ngengine.nostrads.performance'], ['l', '9000', 'org.ngengine.nostrads.performance'],
        ['sample', '250'], ['expiration', String(now + 1200)], ['a', '30100:' + bid.pubkey + ':sibling']
    ]);
    await run(runtime, 'higher rated sibling receives the first and only offer', [strong], true, false, {competingBid});
    await run(runtime, 'strong creative overcomes weak author history',
        [strong, performance(1, ['p', bid.pubkey])], true, false, {competingBid});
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
