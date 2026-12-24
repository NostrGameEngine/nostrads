import {createHash} from 'node:crypto';
import {readFile, readdir, writeFile} from 'node:fs/promises';

// A cached worker must speak the same message format as the client. Version
// both entry points as a unit without touching the integrity-pinned loaders.
export async function versionDisplayAssets(root) {
    const hash = createHash('sha256');
    const pages = {'index.html': 'landing.js', 'embed.html': 'embed-frame.js'};
    for (const file of ['nostrads-client.js', 'nostrads-worker.js', ...Object.values(pages)]) {
        hash.update(await readFile(new URL(file, root)));
    }
    const version = hash.digest('hex').slice(0, 20);
    for (const [file, entry] of Object.entries(pages)) {
        const path = new URL(file, root);
        let html = await readFile(path, 'utf8');
        for (const script of ['nostrads-client.js', entry]) {
            const src = 'src="./' + script + '?v=';
            if (!html.includes(src)) throw new Error('Missing versioned script ' + script + ' in ' + file);
            html = html.replace(/src="\.\/([\w-]+\.js)\?v=[a-f0-9]+"/g, (tag, name) =>
                name === script ? src + version + '"' : tag
            );
        }
        await writeFile(path, html);
    }
}

// A query string on index.js does not propagate to ES module imports. Give the
// editor, its form and every import of the shared session and bindings one URL
// per deployment. Only rewrite the packaged site, never the generated library.
export async function versionConsoleAssets(root, commit) {
    if (!/^[0-9a-f]{40}$/.test(commit ?? '')) throw new Error('A source commit is required.');
    const page = new URL('console/index.html', root);
    const html = await readFile(page, 'utf8');
    await writeFile(page, html.replace(/\b(src|href)="(\.\.?\/[\w./-]+\.(?:js|css))(?:\?v=[a-f0-9]+)?"/g,
        (_, attr, url) => `${attr}="${url}?v=${commit}"`));

    const modules = [new URL('index.js', page)];
    for (const folder of ['components/', 'edit/']) {
        const dir = new URL(folder, page);
        for (const file of await readdir(dir)) {
            if (file.endsWith('.js')) modules.push(new URL(file, dir));
        }
    }
    const localImport = /(\b(?:from\s+|import\(\s*|new URL\(\s*)['"])(\.\.?\/[\w./-]+\.(?:m?js|html))(?:\?v=[a-f0-9]+)?(?=['"])/g;
    for (const file of modules) {
        const source = await readFile(file, 'utf8');
        const versioned = source.replace(localImport, (_, prefix, url) => `${prefix}${url}?v=${commit}`);
        if (source !== versioned) await writeFile(file, versioned);
    }
}
