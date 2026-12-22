import {createHash} from 'node:crypto';
import {readFile, writeFile} from 'node:fs/promises';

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
