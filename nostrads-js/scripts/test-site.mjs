import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { mkdir, readFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import { moduleRoot } from './browser-runtime.mjs';
import { testGetStarted } from './test-get-started.mjs';

async function testDocumentation(runtime, page) {
    const root = runtime.base + '/src/docs/';
    const manifest = JSON.parse(await readFile(resolve(moduleRoot, 'src/embed-integrity.json'), 'utf8'));
    const spec = await readFile(resolve(moduleRoot, '../NIP-AD.md'), 'utf8');
    assert.equal(await (await fetch(root + 'protocol.md')).text(), spec);
    assert.match(spec, /## Adaptive viewer work/);
    assert.match(spec, /### Optional use by clients/);
    assert.doesNotMatch(spec, /## Computing performance|### Delegate penalty calculation|## Ranking and temporary exclusion|### Local history|IndexedDB|localStorage/);
    const flow = spec.split('## Interaction flow')[1].split('\n## ')[0];
    assert.match(flow, /Advertiser\s+Delegate\s+Viewer\s+Advertiser website/);
    assert.doesNotMatch(flow, /rank|score|rating|label|penalt/i);
    const examples = Array.from(spec.matchAll(/```json\n([\s\S]*?)\n```/g), match => JSON.parse(match[1]));
    const events = examples.filter(example => 'kind' in example);
    assert.deepEqual(events.map(event => event.kind), [0, 30100, 1985, 1985, 30101, 30101, 30101, 30101, 30101, 5, 1985]);
    for (const event of events) {
        assert.deepEqual(Object.keys(event).sort(), ['content', 'kind', 'tags']);
        assert(event.tags.every(tag => Array.isArray(tag) && tag.every(value => typeof value === 'string')));
        assert.equal(typeof event.content, 'string');
        if (event.kind === 0 || event.kind === 30100) JSON.parse(event.content);
    }
    await page.goto(root);
    await page.getByRole('heading', {name: 'How it works', exact: true}).waitFor();
    const chapters = await page.locator('#chapters a').evaluateAll(nodes => nodes.map(a => a.href));
    assert(chapters.includes(root + 'protocol.html'));
    assert(!chapters.includes(root + 'ranking.html'));
    for (const asset of ['ranking.html', 'ranking.md', 'ranking.mjs']) {
        assert.equal((await fetch(root + asset)).status, 404, asset);
    }
    for (const chapter of chapters) {
        assert((await page.goto(chapter)).ok(), chapter);
        assert.equal(await page.locator('article h1').count(), 1);
        for (const width of [1366, 320]) {
            await page.setViewportSize({width, height: 900});
            assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), chapter);
        }
        if (chapter.endsWith('/web.html')) {
            const snippet = await page.locator('code.language-html').first().textContent();
            assert(snippet.includes(manifest.file) && snippet.includes(manifest.integrity));
        }
        if (chapter.endsWith('/network.html')) {
            const config = await (await fetch(runtime.base + '/src/console/config.json')).json();
            const main = await page.locator('article').textContent();
            for (const address of [...config.default_relays, ...config.default_blossom_relays,
                ...Object.values(config.blossom_image_origins).flat()]) {
                assert(main.includes(address), 'missing network default in the guide: ' + address);
            }
        }
        if (chapter.endsWith('/java.html')) {
            assert(await page.locator('.language-java .hljs-keyword').count() > 0);
            assert.doesNotMatch(await page.locator('article').textContent(), /includeBuild|import org\./);
        }
    }
}

export async function testSite(runtime, page) {
    const errors = [];
    page.on('pageerror', (error) => errors.push(error.message));
    const config = JSON.parse(await readFile(resolve(moduleRoot, 'src/demo/network.json'), 'utf8'));
    const image = await readFile(resolve(moduleRoot, 'src/imgs/mark.png'));
    const imageUrl = config.imageOrigins[0] + '/' + createHash('sha256').update(image).digest('hex') + '.png';
    await page.route(/^https?:\/\/(?!127\.0\.0\.1:)/, (route) =>
        route.request().url() === imageUrl
            ? route.fulfill({ contentType: 'image/png', headers: {'Access-Control-Allow-Origin': '*'}, body: image })
            : route.abort()
    );
    // Keep the real bundled client, its worker bridge and renderer. Substitute only
    // the network worker's replies so CI needs neither a delegate nor a wallet.
    await page.route(url => url.pathname.endsWith('/nostrads-worker.js'), (route) =>
        route.fulfill({
            contentType: 'text/javascript',
            body: `
        self.invocations = [];
        const pending = [];
        const reply = (request, result) => self.postMessage(JSON.stringify({type:'result',invkId:request.invkId,result}));
        self.deliverOffers = () => {
            for (const request of pending.splice(0)) {
                const text = request.args[0].mimeTypes.length === 1 && request.args[0].mimeTypes[0] === 'text/plain';
                reply(request, [{
                content:JSON.stringify({payload:text ? 'A fictional message from orbit.' : ${JSON.stringify(
                    imageUrl
                )},link:'https://example.com',description:'Network fixture',call_to_action:'Open'}),
                pubkey:'b'.repeat(64),tags:[['d','fixture'],['m',text ? 'text/plain' : 'image/png'],['k','interaction']]
            }, 'a'.repeat(64), text ? null : ${JSON.stringify(imageUrl)}]);
            }
        };
        self.addEventListener('message', event => {
            const request = JSON.parse(event.data);
            if (request.type !== 'invoke') return;
            self.invocations.push(request);
            if (request.method === 'loadAd') pending.push(request);
            else if (request.method === 'initDisplay') reply(request, request.args[0].allowedImageOrigins);
            else reply(request, true);
        });
    `,
        })
    );
    await page.clock.install();
    await page.goto(runtime.base + '/src/');
    const homeTheme = await page.evaluate(() => ({
        background: getComputedStyle(document.body).backgroundColor,
        accent: getComputedStyle(document.documentElement).getPropertyValue('--accent').trim(),
    }));
    // EasyList's generic cosmetic rule must not hide the static app illustration.
    await page.route('**/easylist-fixture.css', (route) =>
        route.fulfill({
            contentType: 'text/css',
            body: '.app-ad { display: none !important; }',
        })
    );
    await page.addStyleTag({ url: runtime.base + '/easylist-fixture.css' });
    const feedImage = page.locator('.app-example img');
    assert(await feedImage.isVisible(), 'My feed illustration was hidden by the generic cosmetic filter');
    assert(await feedImage.evaluate((image) => image.complete && image.naturalWidth > 0), 'My feed image did not load');
    assert.equal(await page.locator('#demo-code, .demo-code').count(), 0);
    assert.equal(await page.locator('.hero .button').getAttribute('href'), '#get-started');
    assert.equal(await page.getByRole('link', {name: 'Try the demo', exact: true}).getAttribute('href'), '#showcase');
    assert.equal(await page.locator('#demo-placements .nostr-ddspace').count(), 2);
    assert.equal(await page.locator('#gallery, .network-section').count(), 0);
    assert.match(await page.locator('h1').textContent(), /Peer-to-peer/);
    await page.waitForFunction(() =>
        [...document.querySelectorAll('#demo-placements .nostr-ddspace')].every((e) => e.hasAttribute('nostrads-uid'))
    );
    const worker = page.workers()[0];
    for (let attempt = 0; attempt < 100; attempt++) {
        if (await worker.evaluate(() => self.invocations.filter((x) => x.method === 'loadAd').length === 2)) break;
        await new Promise((resolve) => setTimeout(resolve, 20));
    }
    const requests = await worker.evaluate(() => self.invocations);
    const options = requests.find((x) => x.method === 'initDisplay').args[0];
    assert.deepEqual(options.relays, config.relays);
    assert.deepEqual(options.advertisersWhitelist, [config.advertiser]);
    assert.deepEqual(options.allowedImageOrigins, config.imageOrigins);
    assert.equal(new URL(options.worker).pathname, '/src/nostrads-worker.js');
    const clientUrl = await page.locator('script[src*="nostrads-client.js"]').getAttribute('src');
    const version = new URL(clientUrl, runtime.base).searchParams.get('v');
    assert(version);
    assert.equal(new URL(worker.url()).searchParams.get('v'), version);
    assert.equal(requests.filter((x) => x.method === 'registerAdspace').length, 2);
    assert(
        await page
            .locator('#demo-placements .nostr-ddspace')
            .evaluateAll((slots) => slots.every((e) => !e.style.backgroundImage)),
        'local artwork filled an empty network slot'
    );
    await page.clock.fastForward(31000);
    assert.match(await page.locator('#network-status').textContent(), /No demo ad has loaded yet/);
    await worker.evaluate(() => self.deliverOffers());
    await page.waitForFunction(() => document.querySelector('#network-status').textContent.startsWith('2 of 2'));
    assert(
        await page
            .locator('#demo-placements .nostr-ddspace')
            .evaluateAll(slots => slots.every(e => e.style.backgroundImage.includes('blob:')))
    );
    assert.equal(
        (await worker.evaluate(() => self.invocations)).filter((x) => x.method === 'confirmAd').length,
        0,
        'ads confirmed without a click'
    );
    await page.locator('#demo-format').selectOption('landscape');
    await page.waitForFunction(() => document.querySelector('.demo-landscape')?.hasAttribute('nostrads-uid'));
    for (let attempt = 0; attempt < 100; attempt++) {
        if (await worker.evaluate(() => self.invocations.filter((x) => x.method === 'loadAd').length === 3)) break;
        await new Promise((resolve) => setTimeout(resolve, 20));
    }
    const changed = await worker.evaluate(() => self.invocations.filter((x) => x.method === 'loadAd').at(-1).args[0]);
    assert.equal(changed.width, changed.height * 2);
    await worker.evaluate(() => self.deliverOffers());
    await page.waitForFunction(() => document.querySelector('.demo-landscape').style.backgroundImage);
    const lifecycle = await worker.evaluate(() => self.invocations.map((x) => x.method));
    assert(lifecycle.includes('cancelAd'), 'previous offer was not cancelled when changing format');
    assert(lifecycle.includes('unregisterAdspace'), 'previous space was not unregistered');
    await page.locator('#demo-content').selectOption('text');
    for (const [format, width, height] of [
        ['square',256,256], ['small-square',250,250], ['landscape',512,256], ['portrait',256,512],
        ['wide',512,128], ['banner',480,60], ['leaderboard',720,90], ['skyscraper',128,512]
    ]) {
        await page.locator('#demo-format').selectOption(format);
        await page.waitForFunction(() => document.querySelector('#flexible-ad')?.hasAttribute('nostrads-uid'));
        const uid = await page.locator('#flexible-ad').getAttribute('nostrads-uid');
        await worker.evaluate(uid => new Promise((resolve, reject) => {
            const timeout = setTimeout(() => { clearInterval(timer); reject(new Error('Demo selection did not reach the worker')); }, 5000);
            const timer = setInterval(() => {
                if (!self.invocations.some(r => r.method === 'loadAd' && r.args[0].uid === uid)) return;
                clearInterval(timer); clearTimeout(timeout); resolve();
            }, 10);
        }), uid);
        const space = await worker.evaluate(uid => self.invocations.find(r => r.method === 'loadAd' && r.args[0].uid === uid).args[0], uid);
        assert.equal(space.width, width);
        assert.equal(space.height, height);
        assert.deepEqual(space.mimeTypes, ['text/plain']);
        await worker.evaluate(() => self.deliverOffers());
        await page.locator('#flexible-ad.nostr-ddspace-text').filter({hasText:'A fictional message from orbit.'}).waitFor();
        await page.waitForFunction(() => document.querySelector('#network-status').textContent.startsWith('2 of 2'));
        await page.setViewportSize({width:320,height:1000});
        assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), `${format} overflowed the page`);
        await page.setViewportSize({width:1280,height:1000});
    }
    await page.locator('#demo-content').selectOption('mixed');
    await page.waitForFunction(() => document.querySelector('#flexible-ad')?.hasAttribute('nostrads-uid'));
    await page.locator('#demo-format').selectOption('square');
    await page.clock.resume();
    await testGetStarted(runtime, page);
    const qaDir = resolve(moduleRoot, 'build/qa');
    await mkdir(qaDir, { recursive: true });
    for (const width of [1440, 768, 390, 320]) {
        await page.setViewportSize({ width, height: 1000 });
        await page.evaluate(() => window.scrollTo({ top: 0, behavior: 'instant' }));
        await new Promise((resolve) => setTimeout(resolve, 150));
        assert(
            await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth),
            `horizontal overflow at ${width}px`
        );
        await page.screenshot({ path: resolve(qaDir, `landing-fixture-${width}.png`), fullPage: true });
    }
    await page.route('**/demo/network.json', (route) => route.fulfill({ status: 503, body: 'Unavailable' }));
    await page.reload();
    await page.waitForFunction(() => document.querySelector('#network-status').dataset.state === 'error');
    assert(
        await page
            .locator('#demo-placements .nostr-ddspace')
            .evaluateAll((slots) => slots.every((e) => !e.style.backgroundImage))
    );
    await page.goto(runtime.base + '/src/console/');
    assert.match(await page.locator('#console-status').textContent(), /log in/i);
    assert.deepEqual(
        await page.evaluate(() => ({
            background: getComputedStyle(document.body).backgroundColor,
            accent: getComputedStyle(document.documentElement).getPropertyValue('--accent').trim(),
        })),
        homeTheme,
        'console palette differs from the homepage'
    );
    const consoleConfig = JSON.parse(await readFile(resolve(moduleRoot, 'src/console/config.json'), 'utf8'));
    assert.equal(consoleConfig.testmode, false, 'public console defaults to test mode');
    const defaults = await page.evaluate(async () => {
        const {default: api} = await import('/src/console/nostr-ads.js');
        const client = api.newDisplayClient([], api.generatePrivateKey(), () => {});
        const origins = client.allowedImageOrigins;
        client.close();
        return {
            relays: Array.from(api.defaultRelays()),
            servers: Array.from(api.defaultBlossomServers()),
            origins
        };
    });
    assert.deepEqual(defaults.relays, consoleConfig.default_relays);
    assert.deepEqual(defaults.servers, consoleConfig.default_blossom_relays);
    const endpoints = consoleConfig.default_blossom_relays;
    const cdns = endpoints.flatMap(origin => consoleConfig.blossom_image_origins[origin] ?? []);
    assert.deepEqual(defaults.origins.sort(), [...new Set([...endpoints, ...cdns])].sort());
    await page.locator('#settings').click();
    await page.locator('#settings-dialog[open]').waitFor();
    assert.deepEqual(
        (await page.locator('#relay-set-textarea').inputValue()).split('\n'),
        consoleConfig.default_relays
    );
    assert.deepEqual(
        (await page.locator('#blossom-set-textarea').inputValue()).split('\n'),
        consoleConfig.default_blossom_relays
    );
    await page.routeWebSocket(/.*/, (socket) =>
        socket.onMessage((message) => {
            const [type, id] = JSON.parse(String(message));
            if (type === 'REQ') socket.send(JSON.stringify(['EOSE', id]));
        })
    );
    const trustedImages = await page.evaluate(async () => {
        const { default: ads } = await import('/src/console/nostr-ads.js');
        const session = await import('/src/console/components/session.js');
        window.nostr = { getPublicKey: async () => ads.getPublicKey('0'.repeat(63) + '1') };
        await session.login('extension', '', '', [], () => {});
        const options = await import('/src/console/components/options.js');
        const defaults = await options.getImageOrigins();
        const blob = '/012abc' + 'e'.repeat(58) + '.png';
        const resolved = options.previewImageUrl('https://24242.io' + blob, defaults);
        if (resolved !== 'https://c.24242.io/012/abc' + blob) throw new Error('Missing 24242 preview');
        localStorage.setItem(await options.localStorageKey('relays'), JSON.stringify(['wss://custom.example']));
        localStorage.setItem(await options.localStorageKey('blossom'), JSON.stringify(['https://custom.example']));
        const custom = { relays: await options.getRelays(), images: await options.getImageOrigins() };
        session.logout();
        delete window.nostr;
        return { defaults, custom };
    });
    assert(
        trustedImages.defaults.includes('https://cdn.azzamo.media'),
        'configured upload CDN is missing from trusted origins'
    );
    assert(trustedImages.defaults.some((origin) => /^https:\/\/npub1.*\.blossom\.band$/.test(origin)));
    assert.deepEqual(
        trustedImages.custom,
        { relays: ['wss://custom.example'], images: ['https://custom.example'] },
        'custom settings should not inherit unselected upload providers or their CDNs'
    );
    const save = page.locator('#settings-dialog button[type="submit"]');
    await page.locator('#relay-set-textarea').fill('wss://my.example/ads');
    await page.locator('#blossom-set-textarea').fill('http://media.example');
    const invalid = page.waitForEvent('dialog').then(async alert => {
        const message = alert.message();
        await alert.accept();
        return message;
    });
    await save.click();
    assert.match(await invalid, /https:/);
    assert(await page.locator('#settings-dialog').isVisible());
    await page.locator('#blossom-set-textarea').fill('https://media.example');
    await save.click();
    await page.waitForFunction(() => !document.querySelector('#settings-dialog'));
    await page.locator('#settings').click();
    assert.equal(await page.locator('#relay-set-textarea').inputValue(), 'wss://my.example/ads');
    assert.equal(await page.locator('#blossom-set-textarea').inputValue(), 'https://media.example');
    await page.locator('#restore-defaults').click();
    assert.deepEqual(
        (await page.locator('#relay-set-textarea').inputValue()).split('\n'),
        consoleConfig.default_relays
    );
    assert.deepEqual(
        (await page.locator('#blossom-set-textarea').inputValue()).split('\n'),
        consoleConfig.default_blossom_relays
    );
    await save.click();
    await page.waitForFunction(() => !document.querySelector('#settings-dialog'));
    await page.evaluate(async () => {
        const { default: ads } = await import('/src/console/nostr-ads.js');
        const { login } = await import('/src/console/components/session.js');
        const { localStorageKey } = await import('/src/console/components/options.js');
        for (const key of ['relays', 'blossom']) {
            if (localStorage.getItem(await localStorageKey(key)) !== null) throw new Error('Defaults were saved as overrides');
        }
        window.nostr = { getPublicKey: async () => ads.getPublicKey('0'.repeat(63) + '1') };
        await login('extension', '', '', []);
    });
    await page.locator('#createNew').click();
    await page.waitForURL('**/console/#new');
    await page.waitForFunction(() => document.querySelectorAll('#adForm .choices--purple').length === 2);
    assert(
        !(await page.locator('body').evaluate((body) => body.classList.contains('locked'))),
        'new ad form is locked'
    );
    assert.equal(await page.locator('#error').isVisible(), false);
    const categoryChoices = page.locator('.choices').filter({ has: page.locator('select[name="category"]') });
    await categoryChoices.locator('input').fill('Attractions');
    await categoryChoices.locator('[data-choice-selectable][data-value="150"]').click();
    const languageChoices = page.locator('.choices').filter({ has: page.locator('select[name="languages"]') });
    for (const [code, name] of [
        ['en', 'English'],
        ['it', 'Italian'],
    ]) {
        await languageChoices.locator('input').fill(name);
        await languageChoices.locator(`[data-choice-selectable][data-value="${code}"]`).click();
    }
    assert.equal(await page.locator('select[name="languages"]').evaluate((select) => select.selectedOptions.length), 2);
    assert.equal(await page.locator('#payloadText').isDisabled(), true);
    assert.equal(await page.locator('#payloadImage').isDisabled(), false);
    await page.locator('select[name="mimeType"]').selectOption('text/plain');
    assert.equal(await page.locator('#payloadText').isDisabled(), false);
    assert.equal(await page.locator('#payloadImage').isDisabled(), true);
    await page.locator('#payloadText').fill('Text preview');

    await page.locator('select[name="mimeType"]').selectOption('image/png');
    await page.locator('#payloadImage').setInputFiles(resolve(moduleRoot, 'src/imgs/mark.png'));
    await page.waitForFunction(() => document.querySelector('#preview').style.backgroundImage.includes('blob:'));
    await page.setViewportSize({ width: 1440, height: 1000 });
    await page.locator('select[name="size"]').selectOption('720x90');
    await page.locator('#open-preview').click();
    assert(await page.locator('.creative-preview-dialog').isVisible());
    await page.waitForFunction(() => document.querySelector('#preview').getBoundingClientRect().width >= 700);
    await page.screenshot({ path: resolve(qaDir, 'console-large-preview.png') });
    await page.getByRole('button', { name: 'Close ad preview', exact: true }).click();
    await page.locator('input[name="link"]').fill('https://example.com');
    assert.equal(
        await page.locator('.session-note,.table-note,.editor-preview').count(),
        0,
        'implementation notes or the small preview remained in the console'
    );

    page.on('dialog', (dialog) => dialog.accept('yes'));
    await page.locator('textarea[name="description"]').fill('Campaign fixture');
    await page.locator('textarea[name="context"]').fill('Test campaign context');
    await page.locator('input[name="bid"]').fill('1');
    await page.locator('input[name="expire_at"]').fill(new Date(Date.now() + 7 * 86400000).toISOString().slice(0, 10));
    await page.locator('input[name="nwc"]').fill('nostr+walletconnect://fixture-wallet');
    await page.locator('input[name="callToAction"]').fill('Open');
    assert(
        await page.locator('#adForm').evaluate((form) => form.checkValidity()),
        'hidden text field blocked an image campaign'
    );
    await page.locator('select[name="mimeType"]').selectOption('text/plain');
    assert(
        await page.locator('#adForm').evaluate((form) => form.checkValidity()),
        'hidden file field blocked a text campaign'
    );
    await page.locator('select[name="mimeType"]').selectOption('image/png');
    for (const width of [1440, 390]) {
        await page.setViewportSize({ width, height: 1000 });
        assert(
            await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth),
            `console overflow at ${width}px`
        );
        await page.screenshot({ path: resolve(qaDir, `console-form-${width}.png`), fullPage: true });
    }
    await testDocumentation(runtime, page);
    assert.equal(errors.length, 0, errors.join('\n'));
    console.log(`Screenshots (offline fixtures): ${qaDir}`);
}
