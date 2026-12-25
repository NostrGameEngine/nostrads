import {mkdir, readFile, writeFile, copyFile, rm} from 'node:fs/promises';
import {Marked} from 'marked';
import hljs from 'highlight.js/lib/core';
import java from 'highlight.js/lib/languages/java';
import groovy from 'highlight.js/lib/languages/groovy';
import javascript from 'highlight.js/lib/languages/javascript';
import xml from 'highlight.js/lib/languages/xml';
import json from 'highlight.js/lib/languages/json';
import bash from 'highlight.js/lib/languages/bash';

for (const [name, grammar] of Object.entries({java, groovy, javascript, xml, json, bash})) {
    hljs.registerLanguage(name, grammar);
}

const source = new URL('../docs/', import.meta.url);
const output = new URL('../src/docs/', import.meta.url);
const github = 'https://github.com/NostrGameEngine/nostrads';
const embed = JSON.parse(await readFile(new URL('../embed-integrity.json', output), 'utf8'));
const pages = [
    ['index', 'Overview', 'Start here'],
    ['web', 'Web & JavaScript', 'Integration'],
    ['java', 'Java', 'Integration'],
    ['network', 'Relays & Blossom', 'Integration'],
    ['moderation', 'Moderation labels', 'Integration'],
    ['clicks', 'Website confirmation', 'Operations'],
    ['delegate', 'Run a delegate', 'Operations'],
    ['protocol', 'NIP-AD specification', 'Reference']
];
await mkdir(output, {recursive: true});
// An incremental wiki build must also retire previously generated public files.
for (const asset of ['ranking.html', 'ranking.md', 'ranking.mjs']) {
    await rm(new URL(asset, output), {force: true});
}
for (const asset of ['docs.css', 'docs.js']) {
    await copyFile(new URL(asset, source), new URL(asset, output));
}

for (const [index, [id, title, section]] of pages.entries()) {
    const file = id === 'protocol' ? '../../NIP-AD.md' : id + '.md';
    const markdown = (await readFile(new URL(file, source), 'utf8'))
        .replaceAll('{{loader}}', embed.file).replaceAll('{{integrity}}', embed.integrity);
    const contents = [];
    const parser = new Marked({
        renderer: {
            code({lang, text}) {
                if (!hljs.getLanguage(lang)) return false;
                const html = hljs.highlight(text, {language: lang}).value;
                return `<pre><code class="language-${lang}">${html}</code></pre>\n`;
            },
            heading({tokens, depth, text}) {
                const anchor = text.toLowerCase().replace(/[^a-z0-9 -]/g, '').trim().replace(/ +/g, '-');
                const label = this.parser.parseInline(tokens);
                if (depth === 2) contents.push(`<a href="#${anchor}">${label}</a>`);
                return `<h${depth} id="${anchor}">${label}</h${depth}>\n`;
            }
        }
    });
    await writeFile(new URL(id + '.md', output), markdown);
    const body = parser.parse(markdown)
        .replaceAll('<table>', '<div class="table-wrap"><table>').replaceAll('</table>', '</table></div>');
    const links = pages.map(([page, name, group], i) =>
        (pages[i - 1]?.[2] === group ? '' : `<h2>${group}</h2>`) +
        `<a href="./${page}.html"${id === page ? ' aria-current="page"' : ''}>${name}</a>`
    ).join('\n');
    const neighbor = (offset, direction) => {
        const page = pages[index + offset];
        return page ? `<a href="./${page[0]}.html"><small>${direction}</small>${page[1]}</a>` : '<span></span>';
    };
    const html = `<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <meta http-equiv="Content-Security-Policy" content="default-src 'self'; object-src 'none'; base-uri 'none'">
  <title>${title} · NostrAds documentation</title>
  <link rel="icon" type="image/png" href="../imgs/mark.png">
  <link rel="stylesheet" href="./docs.css">
  <script defer src="./docs.js"></script>
</head>
<body>
  <a class="skip" href="#main">Skip to content</a>
  <header><div class="bar">
    <a class="brand" href="../"><img src="../imgs/mark.png" width="36" height="36" alt="">nostr<span>ads</span></a>
    <a href="./index.html" class="section">Documentation</a>
    <nav aria-label="Main"><a href="../#get-started">Get started</a><a href="${github}">GitHub ↗</a></nav>
  </div></header>
  <div class="layout">
    <nav class="menu" aria-label="Documentation">
      <button type="button" aria-expanded="false" aria-controls="chapters">Contents <span>⌄</span></button>
      <div id="chapters">${links}</div>
    </nav>
    <main id="main">
      <div class="crumb"><a href="./index.html">Docs</a> / ${section}</div>
      <article>${body}</article>
      <nav class="pages" aria-label="More documentation">${neighbor(-1, '← Previous')}${neighbor(1, 'Next →')}</nav>
    </main>
    <aside><h2>On this page</h2>${contents.join('\n')}
      <a class="source" href="./${id}.md">Markdown source ↗</a>
    </aside>
  </div>
</body>
</html>`;
    await writeFile(new URL(id + '.html', output), html + '\n');
}
