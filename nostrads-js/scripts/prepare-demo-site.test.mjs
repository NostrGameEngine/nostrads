import assert from 'node:assert/strict';
import { test } from 'node:test';
import { mkdtemp, mkdir, readFile, writeFile, rm } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { pathToFileURL } from 'node:url';
import { versionConsoleAssets, versionDisplayAssets } from './version-display-assets.mjs';
import { prepareDemoSite } from './prepare-demo-site.mjs';

const commit = 'a'.repeat(40);
const publicFakeWallet = 'nostr+walletconnect://fake-demo-wallet?relay=wss%3A%2F%2Ftest.example';

async function fixture(run) {
    const root = await mkdtemp(join(tmpdir(), 'nostrads-site-'));
    try {
        await mkdir(join(root, 'console/edit'), {recursive: true});
        await mkdir(join(root, 'imgs'));
        for (const asset of ['imgs/mark.png', 'imgs/game-placement.webp', 'theme.css', 'nostr-ads.css', 'embed.html', 'landing.js']) {
            await writeFile(join(root, asset), 'fixture');
        }
        await writeFile(join(root, 'console/config.json'), JSON.stringify({
            testmode: false, default_relays: ['wss://current.example'],
            testmode_config: {default_relays: ['wss://demo.example']}
        }));
        for (const page of ['index.html', 'console/index.html', 'console/edit/index.html', 'console/debug.html']) {
            await writeFile(join(root, page), '<a href="../docs/">Documentation</a><link rel="stylesheet" href="./style.css">' +
                '<script src="./edit.js"></script><script src="https://example.com/external.js"></script>');
        }
        await run(root);
    } finally { await rm(root, {recursive: true, force: true}); }
}

test('demo deployment uses the tested website settings and retains only the existing public fake wallet', async () => {
    await fixture(async root => {
        const previous = {testmode: true, default_relays: ['wss://obsolete.example'],
            testmode_config: {nwc: publicFakeWallet, arbitrary: 'must not be copied'}};
        await prepareDemoSite(root, previous, commit);
        const config = JSON.parse(await readFile(join(root, 'console/config.json')));
        assert.deepEqual(config, {testmode: true, default_relays: ['wss://current.example'],
            testmode_config: {default_relays: ['wss://demo.example'], nwc: publicFakeWallet}});
        assert.deepEqual(JSON.parse(await readFile(join(root, 'deployment.json'))), {sourceCommit: commit, mode: 'demo'});
    });
});

test('the demo serves the console assets and redirects its home to the main site', async () => {
    await fixture(async root => {
        await prepareDemoSite(root, {}, commit);
        assert.equal(await readFile(join(root, '_redirects'), 'utf8'),
            '/ https://nostr-ads.ngengine.org/ 302\n/index.html https://nostr-ads.ngengine.org/ 302\n');
        assert((await readFile(join(root, 'console/index.html'), 'utf8')).includes('href="https://nostr-ads.ngengine.org/docs/"'));
        for (const removed of ['index.html', 'embed.html', 'landing.js', 'imgs/game-placement.webp']) {
            await assert.rejects(readFile(join(root, removed)), {code: 'ENOENT'});
        }
        for (const kept of ['console/index.html', 'theme.css', 'nostr-ads.css', 'imgs/mark.png']) {
            assert((await readFile(join(root, kept))).length > 0);
        }
        assert.match(await readFile(join(root, '404.html'), 'utf8'), /href="\/console\/"/);
    });
});

test('HTML entrypoints and Choices assets receive a build version; external scripts stay unchanged', async () => {
    await fixture(async root => {
        await prepareDemoSite(root, {}, commit);
        const first = await readFile(join(root, 'console/edit/index.html'), 'utf8');
        assert(first.includes(`src="./edit.js?v=${commit}"`));
        assert(first.includes(`href="./style.css?v=${commit}"`));
        assert(first.includes('src="https://example.com/external.js"'));
        assert(!JSON.parse(await readFile(join(root, 'console/config.json'))).testmode_config.nwc);
        assert.match(await readFile(join(root, '_headers'), 'utf8'), /Cache-Control: no-cache/);
        await prepareDemoSite(root, {}, commit);
        assert.equal(await readFile(join(root, 'console/edit/index.html'), 'utf8'), first);
        const nextCommit = 'b'.repeat(40);
        await prepareDemoSite(root, {}, nextCommit);
        assert((await readFile(join(root, 'console/edit/index.html'), 'utf8')).includes(`src="./edit.js?v=${nextCommit}"`));
    });
});

test('production wallet fields are never carried into a demo and invalid build IDs fail before writing', async () => {
    await fixture(async root => {
        const previous = {testmode: false, testmode_config: {nwc: 'private-wallet'}};
        await assert.rejects(prepareDemoSite(root, previous, 'invalid'), /source commit/);
        assert.equal(JSON.parse(await readFile(join(root, 'console/config.json'))).testmode, false);
        await prepareDemoSite(root, previous, commit);
        assert(!JSON.parse(await readFile(join(root, 'console/config.json'))).testmode_config.nwc);
    });
});

test('home and embed use a new client and worker version when only the worker changes', async () => {
    await fixture(async root => {
        const site = pathToFileURL(root + '/');
        for (const file of ['index.html', 'embed.html', 'landing.js', 'embed-frame.js']) {
            await writeFile(join(root, file), await readFile(new URL('../src/' + file, import.meta.url)));
        }
        await writeFile(join(root, 'nostrads-client.js'), 'client');
        const version = async () => {
            await versionDisplayAssets(site);
            const versions = new Set();
            for (const file of ['index.html', 'embed.html']) {
                const html = await readFile(join(root, file), 'utf8');
                const matches = [...html.matchAll(/src="\.\/(?:nostrads-client|landing|embed-frame)\.js\?v=([a-f0-9]{20})"/g)];
                assert.equal(matches.length, 2);
                for (const match of matches) versions.add(match[1]);
            }
            assert.equal(versions.size, 1);
            return [...versions][0];
        };
        await writeFile(join(root, 'nostrads-worker.js'), 'worker 1');
        const first = await version();
        assert.equal(await version(), first);
        await writeFile(join(root, 'nostrads-worker.js'), 'worker 2');
        assert.notEqual(await version(), first);
    });
});

test('console imports, compiled bindings and the editor form share the deployment version', async () => {
    await fixture(async root => {
        const site = pathToFileURL(root + '/');
        await mkdir(join(root, 'console/components'));
        const modules = ['index.html', 'index.js', 'components/session.js', 'components/options.js',
            'components/private-campaigns.js', 'edit/edit.js', 'edit/creative.js', 'edit/preview.js'];
        for (const file of modules) {
            await writeFile(join(root, 'console', file), await readFile(new URL('../src/console/' + file, import.meta.url)));
        }
        const read = file => readFile(join(root, 'console', file), 'utf8');
        for (const sha of [commit, commit, 'b'.repeat(40)]) {
            await versionConsoleAssets(site, sha);
            const html = await read('index.html');
            assert(html.includes(`src="./index.js?v=${sha}"`));
            assert(html.includes(`href="./edit/edit.css?v=${sha}"`));
            const dashboard = await read('index.js');
            assert(dashboard.includes(`import('./edit/edit.js?v=${sha}')`));
            assert(dashboard.includes(`new URL('./edit/form.html?v=${sha}'`));
            assert(dashboard.includes(`from './components/session.js?v=${sha}'`));
            assert((await read('components/private-campaigns.js')).includes(`from './session.js?v=${sha}'`));
            assert((await read('edit/edit.js')).includes(`from '../components/session.js?v=${sha}'`));
            for (const file of ['components/session.js', 'components/options.js']) {
                assert((await read(file)).includes(`from '../nostr-ads.js?v=${sha}'`));
            }
        }
        await prepareDemoSite(root, {}, commit);
        assert((await read('index.html')).includes(`src="./index.js?v=${commit}"`));
    });
});
