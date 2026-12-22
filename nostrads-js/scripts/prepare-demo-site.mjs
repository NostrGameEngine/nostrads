import { readFile, readdir, rm, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';

export async function prepareDemoSite(root, previousConfig, commit) {
    if (!/^[0-9a-f]{40}$/.test(commit ?? '')) throw new Error('A source commit is required.');
    const path = join(root, 'console/config.json');
    const config = JSON.parse(await readFile(path, 'utf8'));
    config.testmode = true;
    // Preserve only the fake wallet already published by the demo, never a runner secret.
    const publicTestWallet = previousConfig?.testmode_config?.nwc;
    if (previousConfig?.testmode && typeof publicTestWallet === 'string') {
        config.testmode_config = {...config.testmode_config, nwc: publicTestWallet};
    }
    await writeFile(path, `${JSON.stringify(config, null, 2)}\n`);
    for (const page of ['console/index.html', 'console/edit/index.html', 'console/debug.html']) {
        const path = join(root, page);
        const html = await readFile(path, 'utf8');
        const versioned = html.replace(/\b(src|href)="((?!https?:)[^"?]+\.(?:js|css))(?:\?v=[0-9a-f]{40})?"/g,
            (_, attribute, url) => `${attribute}="${url}?v=${commit}"`);
        await writeFile(path, versioned.replace('href="../docs/"', 'href="https://nostr-ads.ngengine.org/docs/"'));
    }
    // Keep the console and its shared styles and branding in the Pages artifact.
    const consoleAssets = new Set(['console', 'imgs', 'theme.css', 'nostr-ads.css']);
    for (const entry of await readdir(root)) {
        if (!consoleAssets.has(entry)) await rm(join(root, entry), {recursive: true});
    }
    for (const entry of await readdir(join(root, 'imgs'))) {
        if (entry !== 'mark.png') await rm(join(root, 'imgs', entry), {recursive: true});
    }
    const home = 'https://nostr-ads.ngengine.org/';
    await writeFile(join(root, '_redirects'), `/ ${home} 302\n/index.html ${home} 302\n`);
    // A top-level 404 prevents Pages from treating missing paths as SPA routes.
    await writeFile(join(root, '404.html'), `<!doctype html>
<html lang="en">
<head><meta charset="utf-8"><title>Page not found</title></head>
<body><h1>Page not found</h1><p><a href="/console/">Demo console</a> · <a href="${home}">NostrAds website</a></p></body>
</html>
`);
    await writeFile(join(root, '_headers'), '/*\n  Cache-Control: no-cache\n');
    await writeFile(join(root, '.nojekyll'), '');
    await writeFile(join(root, 'deployment.json'), `${JSON.stringify({sourceCommit: commit, mode: 'demo'}, null, 2)}\n`);
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
    const [root, previousPath] = process.argv.slice(2);
    const previousConfig = JSON.parse(await readFile(previousPath, 'utf8'));
    await prepareDemoSite(root, previousConfig, process.env.GITHUB_SHA);
}
