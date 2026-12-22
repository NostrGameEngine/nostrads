const menu = document.querySelector('.menu button');
menu.addEventListener('click', () => {
    menu.setAttribute('aria-expanded', String(menu.getAttribute('aria-expanded') !== 'true'));
});

for (const pre of document.querySelectorAll('pre')) {
    const box = document.createElement('div');
    box.className = 'example';
    const code = pre.querySelector('code');
    const bar = document.createElement('div');
    bar.textContent = code.className.replace('language-', '') || 'Code';
    const copy = document.createElement('button');
    copy.textContent = 'Copy';
    copy.type = 'button';
    copy.addEventListener('click', async () => {
        try {
            await navigator.clipboard.writeText(code.textContent.trimEnd());
            copy.textContent = 'Copied';
        } catch {
            const range = document.createRange();
            range.selectNodeContents(code);
            document.getSelection().removeAllRanges();
            document.getSelection().addRange(range);
            copy.textContent = document.execCommand('copy') ? 'Copied' : 'Text selected';
        }
        setTimeout(() => { copy.textContent = 'Copy'; }, 1800);
    });
    bar.append(copy);
    pre.replaceWith(box);
    box.append(bar, pre);
}
