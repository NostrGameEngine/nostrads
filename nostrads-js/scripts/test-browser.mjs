import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {browserRuntime} from './browser-runtime.mjs';

const test = process.argv[2] || 'renderer';
if (!['renderer','publication','site','upload'].includes(test)) throw new Error('Unknown browser test');
const runtime = await browserRuntime();
try {
    const page = await runtime.browser.newPage({viewport:{width:1440,height:1000}});
    if (test === 'upload') {
        const defaults = await (await fetch(runtime.base + '/src/console/config.json')).json();
        const relays = new Set();
        await page.routeWebSocket(/.*/, socket => {
            relays.add(new URL(socket.url()).origin);
            socket.onMessage(message => {
                const [type, id] = JSON.parse(String(message));
                if (type === 'REQ') socket.send(JSON.stringify(['EOSE', id]));
            });
        });
        const bytes = Buffer.from([1,2,3]);
        const hash = createHash('sha256').update(bytes).digest('hex');
        let fixture = {url:`https://cdn.example/${hash}.png`,sha256:hash,size:3,type:'image/png',uploaded:1};
        let destinationRequests = 0;
        await page.route('https://cdn.example/**', route => { destinationRequests++; return route.abort(); });
        await page.route('https://upload.example/upload', async route => {
            assert.deepEqual(route.request().postDataBuffer(), bytes);
            await route.fulfill({status:201,contentType:'application/json',body:JSON.stringify(fixture),
                headers:{'Access-Control-Allow-Origin':'*'}});
        });
        await page.goto(runtime.base + '/browser-tests/upload.html');
        await page.evaluate(async () => {
            const {default: ads} = await import('/src/console/nostr-ads.js');
            window.uploadClient = ads.newAdvertiserClient([], '0'.repeat(63) + '1', ['https://upload.example']);
        });
        const upload = () => page.evaluate(async () => {
            try { return {descriptor:await window.uploadClient.uploadImage({imageData:new Uint8Array([1,2,3]),mimeType:'image/png'})}; }
            catch (error) { return {error:String(error)}; }
        });
        // Let Playwright serve the fixtures, but prevent any live network traffic
        // even if an endpoint or a route matcher changes.
        await page.context().setOffline(true);
        const accepted = await upload();
        assert.equal(accepted.descriptor?.url, fixture.url, accepted.error);
        for (const invalid of [{...fixture,size:4}, {...fixture,url:`http://cdn.example/${hash}.png`},
            {...fixture,url:`https://cdn.example/${'0'.repeat(64)}.png`,sha256:'0'.repeat(64)}]) {
            fixture = invalid;
            assert((await upload()).error, 'invalid upload descriptor was accepted');
        }
        assert.equal(destinationRequests, 0, 'descriptor validation unexpectedly requested a CDN');
        await page.evaluate(() => window.uploadClient.close());

        assert.equal(relays.size, 0, 'an explicit empty relay list must stay empty');
        const uploads = new Set();
        await page.route(/^https:\/\//, async route => {
            const {origin, pathname} = new URL(route.request().url());
            if (pathname !== '/upload') return route.abort();
            uploads.add(origin);
            assert.deepEqual(route.request().postDataBuffer(), bytes);
            await route.fulfill({status:201,contentType:'application/json',
                body:JSON.stringify({url:origin + '/' + hash + '.png',sha256:hash,size:3,type:'image/png',uploaded:1}),
                headers:{'Access-Control-Allow-Origin':'*'}});
        });
        await page.evaluate(async () => {
            const {default: api} = await import('/src/console/nostr-ads.js');
            window.uploadClient = api.newAdvertiserClient(undefined, '0'.repeat(63) + '1');
        });
        const response = await upload();
        assert(response.descriptor, response.error);
        for (let i = 0; i < 100 && (uploads.size < defaults.default_blossom_relays.length ||
            relays.size < defaults.default_relays.length); i++) await page.waitForTimeout(50);
        assert.deepEqual([...uploads].sort(), defaults.default_blossom_relays.slice().sort());
        assert.deepEqual([...relays].sort(), defaults.default_relays.slice().sort());
        await page.evaluate(() => window.uploadClient.close());
    } else if (test !== 'site') {
        await page.goto(`${runtime.base}/browser-tests/${test}.html`);
        await page.waitForFunction(() => ['passed','failed'].includes(document.body.dataset.testStatus), null, {timeout:30000});
        const result = await page.locator('body').evaluate(body => ({status:body.dataset.testStatus,error:body.dataset.testError}));
        assert.equal(result.status, 'passed', result.error);
        if (test === 'renderer') {
            // The same server can return different bytes after the moderator signs the label.
            const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=', 'base64');
            const digest = createHash('sha256').update(png).digest('hex');
            await page.route('https://media.example/**', route => route.fulfill({
                status:200, body:png, contentType:'image/png', headers:{'Access-Control-Allow-Origin':'*'}
            }));
            for (const hash of [digest, '0'.repeat(64)]) {
                await page.evaluate(async hash => {
                    const {default: renderer} = await import('/src/console/ad-render.js');
                    const target = document.createElement('div');
                    target.id = 'moderated-image';
                    document.body.appendChild(target);
                    window.imageDisposers = renderer.render(target, {
                        payload:'https://media.example/' + hash + '.png', mimeType:'image/png',
                        link:'https://example.com', actionType:'interaction'
                    }, () => {}, error => { target.dataset.error = error; },
                    {verifyImage:true, allowedImageOrigins:['https://media.example']});
                }, hash);
                await page.waitForFunction(() => {
                    const target = document.querySelector('#moderated-image');
                    return target.dataset.error || target.style.backgroundImage;
                });
                const rendered = await page.locator('#moderated-image').evaluate(target => {
                    const state = {image:target.style.backgroundImage, error:target.dataset.error};
                    window.imageDisposers.forEach(dispose => dispose());
                    target.remove();
                    return state;
                });
                if (hash === digest) assert.match(rendered.image, /blob:/, rendered.error);
                else {
                    assert.equal(rendered.image, '');
                    assert.match(rendered.error, /verify/);
                }
            }

            let redirected = 0;
            await page.route('https://outside.example/**', route => {
                redirected++;
                return route.abort();
            });
            await page.route('https://media.example/redirect.png', route => route.fulfill({
                status: 307,
                headers: {Location: 'https://outside.example/banner.png', 'Access-Control-Allow-Origin': '*'}
            }));
            const failed = await page.evaluate(async () => {
                const {default: renderer} = await import('/src/console/ad-render.js');
                const target = document.createElement('div');
                return new Promise(resolve => {
                    renderer.render(target, {
                        payload: 'https://media.example/redirect.png', mimeType: 'image/png',
                        link: 'https://example.com', actionType: 'interaction'
                    }, () => resolve(false), () => resolve(true), {allowedImageOrigins: ['https://media.example']});
                    setTimeout(() => resolve(false), 3000);
                });
            });
            assert(failed, 'redirected image was not rejected');
            assert.equal(redirected, 0, 'the browser contacted the redirect destination');

            // Real browser input is distinct from dispatchEvent()/element.click().
            await page.evaluate(async () => {
                const {default: renderer} = await import('/src/console/ad-render.js');
                const target = document.createElement('div');
                target.id = 'trusted-click';
                target.style.cssText = 'width:200px;height:100px';
                document.body.appendChild(target);
                window.trustedConfirmations = 0;
                window.open = url => { window.trustedOpened = url; };
                const event = {content:JSON.stringify({payload:'Activate',link:'https://example.com/?existing=1#section'}),
                    pubkey:'b'.repeat(64),tags:[['d','some/id &é'],['m','text/plain'],['k','interaction']]};
                const original = event.content;
                renderer.renderEvent(target, event,
                    () => window.trustedConfirmations++, error => { throw new Error(error); }, {offerId:'a'.repeat(64)});
                if (event.content !== original) throw new Error('Renderer changed the signed campaign');
            });
            await page.locator('#trusted-click').click();
            await page.locator('#trusted-click').press('Enter');
            assert.equal(await page.evaluate(() => window.trustedConfirmations), 1, 'real activations were not confirmed exactly once');
            assert.equal(await page.evaluate(() => window.trustedOpened), 'https://example.com/?existing=1#section&nostrads-bid-author='+'b'.repeat(64)+'&nostrads-bid-d=some%2Fid%20%26%C3%A9&nostrads-bid-offer='+'a'.repeat(64));
        }
    } else {
        const {testSite} = await import('./test-site.mjs');
        await testSite(runtime, page);
        const {testModeration} = await import('./test-moderation.mjs');
        await testModeration(runtime);
    }
    console.log(`Browser ${test} test passed.`);
} finally { await runtime.close(); }
