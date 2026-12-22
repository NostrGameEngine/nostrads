import {adSizes, adContent, isAdCategory, isAdLanguage, isAppKey, websiteOptions} from './website-options.js?v=3';

import {placementModeration} from './placement-moderation.js';

const form = document.querySelector('#website-code-form');
const keyInput = document.querySelector('#website-appkey');
const keyHelp = document.querySelector('#appkey-help');
const keyHint = keyHelp.textContent;
const languageInput = document.querySelector('#website-language');
const categoryInput = document.querySelector('#website-category');
const categoryMode = document.querySelector('#category-mode');
const moderatorInput = document.querySelector('#website-moderator');
const generateButton = document.querySelector('#generate-code');
const status = document.querySelector('#setup-status');
const result = document.querySelector('#website-code-result');
const code = document.querySelector('#website-code');
const copyButton = document.querySelector('#copy-website-code');
const preview = document.querySelector('#website-preview');
const readModeration = placementModeration(moderatorInput);
let generation = 0;
let previewTimer;
let profileTimer;
let currentLookup;

function showProfile(state, message) {
    keyHelp.dataset.state = state;
    keyHelp.textContent = message;
}

function clearProfile() {
    clearTimeout(profileTimer);
    currentLookup?.network?.close();
    currentLookup = null;
    showProfile('', keyHint);
}

async function readProfile(lookup) {
    const [{default: ads}, options] = await Promise.all([import('./console/nostr-ads.js?v=3'), websiteOptions()]);
    if (lookup !== currentLookup) return;
    lookup.network = ads.newConsoleNetwork();
    return lookup.network.checkPaymentProfile(options.relays, lookup.key);
}

async function checkProfile(lookup) {
    showProfile('checking', 'Checking this profile for a Lightning address…');
    let timer;
    try {
        const profile = await Promise.race([
            readProfile(lookup),
            new Promise(resolve => { timer = setTimeout(() => resolve({status: 'unavailable'}), 25000); })
        ]);
        if (lookup !== currentLookup) return false;
        if (profile.status === 'address' || profile.status === 'lnurl') {
            showProfile('success', profile.status === 'address'
                ? `Payments go to ${profile.address}.`
                : 'This profile has a Lightning payment link (LNURL).');
            lookup.expires = Date.now() + 30000;
            return true;
        }
        if (profile.status === 'missing') {
            showProfile('warning', 'This profile has no Lightning address. Add one to the app’s Nostr profile and publish the update to receive payments.');
        } else if (profile.status === 'invalid') {
            showProfile('warning', 'The Lightning address or LNURL on this Nostr profile is invalid. Update the profile before generating code.');
        } else {
            showProfile('warning', 'Couldn’t find this profile on the relays. Check the public key or try again.');
        }
    } catch {
        if (lookup === currentLookup) showProfile('warning', 'Couldn’t check the Lightning address. Try again in a moment.');
    } finally {
        clearTimeout(timer);
        lookup.network?.close();
        lookup.network = null;
        if (lookup === currentLookup && !lookup.expires) currentLookup = null;
    }
    return false;
}

function paymentReady(key) {
    clearTimeout(profileTimer);
    // Share an in-flight lookup with Generate. Only reuse successful checks briefly.
    if (currentLookup?.key === key && (!currentLookup.expires || currentLookup.expires > Date.now())) {
        return currentLookup.result;
    }
    clearProfile();
    const lookup = currentLookup = {key};
    lookup.result = checkProfile(lookup);
    return lookup.result;
}

keyInput.addEventListener('input', () => {
    clearProfile();
    const key = keyInput.value.trim().toLowerCase();
    if (isAppKey(key)) profileTimer = setTimeout(() => paymentReady(key), 350);
});

async function loadChoices(select, file, labelId, placeholder, format) {
    try {
        const response = await fetch(new URL('./console/data/' + file, import.meta.url));
        if (!response.ok) throw new Error('Options unavailable');
        const choices = format(await response.json());
        new Choices(select, {
            choices,
            labelId,
            placeholderValue: placeholder,
            removeItemButton: true,
            allowHTML: false,
            shouldSort: false,
            itemSelectText: '',
            searchResultLimit: 40
        });
    } catch {
        select.hidden = true;
        const message = document.createElement('p');
        message.textContent = 'Options unavailable. Reload to try again.';
        select.after(message);
    }
}

loadChoices(languageInput, 'languages.json', 'language-label', 'Any language', entries =>
    Object.entries(entries).filter(([code]) => isAdLanguage(code))
        .map(([value, name]) => ({value, label: name + ' (' + value + ')'})));
loadChoices(categoryInput, 'categories.json', 'category-label', 'Any category', entries =>
    entries.filter(({id}) => isAdCategory(id)).map(({id, label}) => ({value: id, label})));

categoryInput.addEventListener('change', () => {
    categoryMode.hidden = categoryInput.selectedOptions.length === 0;
    if (categoryMode.hidden) form.elements.categoryMode.value = 'prefer';
    reset();
});
languageInput.addEventListener('change', reset);

function reset() {
    generation++;
    clearInterval(previewTimer);
    result.hidden = true;
    code.textContent = '';
    preview.replaceChildren();
    status.textContent = '';
    delete status.dataset.state;
    keyInput.removeAttribute('aria-invalid');
    moderatorInput.removeAttribute('aria-invalid');
    generateButton.disabled = false;
    generateButton.textContent = 'Generate code for my website';
    copyButton.textContent = 'Copy code';
}

function watchPreview(frame, attempt, moderated) {
    const message = document.createElement('p');
    message.id = 'website-preview-status';
    message.setAttribute('role', 'status');
    message.textContent = 'Loading demo preview…';
    const started = Date.now();
    let timer;
    function update() {
        if (attempt !== generation || !frame.isConnected) { clearInterval(timer); return; }
        let placement;
        let slot;
        try {
            placement = frame.contentDocument?.querySelector('iframe');
            slot = placement?.contentDocument?.querySelector('#website-ad');
            if (placement && placement.ownerDocument.defaultView.getComputedStyle(placement).display === 'none') {
                message.dataset.state = 'error';
                message.textContent = 'Your browser is hiding the preview. Check its content blockers and try again.';
                return;
            }
        } catch (_) {}
        if (slot?.style.backgroundImage || (slot?.firstChild?.nodeType === Node.TEXT_NODE && slot.getAttribute('role') === 'link')) {
            message.hidden = true;
            clearInterval(timer);
            return;
        }
        if (slot?.textContent === 'Ad unavailable') {
            message.dataset.state = 'error';
            message.textContent = 'The demo preview could not load. Try generating the code again.';
        } else if (!slot && Date.now() - started >= 15000) {
            message.dataset.state = 'error';
            message.textContent = 'The demo preview could not start. Check your browser’s content blockers and try again.';
        } else if (slot) {
            delete message.dataset.state;
            message.textContent = Date.now() - started >= 30000
                ? (moderated
                    ? 'Waiting for a demo ad with all the required labels from your moderator.'
                    : 'No demo ad matches yet. Try another format or clear the language and category filters.')
                : 'Loading demo preview…';
        }
    }
    preview.prepend(message);
    frame.addEventListener('load', update);
    timer = setInterval(update, 500);
    previewTimer = timer;
    update();
}

async function embedIntegrity() {
    const response = await fetch(new URL('./embed-integrity.json?v=3', import.meta.url), {cache: 'no-cache'});
    if (!response.ok) throw new Error('Embed integrity unavailable');
    const {file, integrity} = await response.json();
    if (!/^embed\.v[1-9][0-9]*\.js$/.test(file) || !/^sha384-[A-Za-z0-9+/]{64}$/.test(integrity)) {
        throw new Error('Invalid embed integrity');
    }
    return {file, integrity};
}

function embedCode({id, scriptUrl, integrity, appKey, moderatorKey, moderatorRules, size, content, languages, categories, requireCategory, network}) {
    return `<div id="${id}"></div>\n\n` +
        `<script async src="${scriptUrl}"\n` +
        `        integrity="${integrity}"\n` +
        '        crossorigin="anonymous"\n' +
        (network ? `        data-network="${network}"\n` : '') +
        `        data-target="${id}"\n` +
        `        data-app-key="${appKey}"\n` +
        (languages.length ? `        data-languages="${languages.join(',')}"\n` : '') +
        (categories.length ? `        data-categories="${categories.join(',')}"\n` : '') +
        (requireCategory ? '        data-require-category="true"\n' : '') +
        (moderatorKey ? `        data-moderator-key="${moderatorKey}"\n        data-moderator-rules="${moderatorRules.join(',')}"\n` : '') +
        `        data-size="${size}"\n` +
        `        data-content="${content}"></script>`;
}

form.addEventListener('input', event => {
    if (!event.target.classList.contains('choices__input')) reset();
});
window.addEventListener('pagehide', reset);
window.addEventListener('pagehide', clearProfile);

form.addEventListener('submit', async event => {
    event.preventDefault();
    reset();
    const appKey = keyInput.value.trim().toLowerCase();
    if (!isAppKey(appKey)) {
        keyInput.setAttribute('aria-invalid', 'true');
        status.dataset.state = 'error';
        status.textContent = 'Enter a valid public npub for your app.';
        keyInput.focus();
        return;
    }
    const size = form.elements.size.value;
    const content = form.elements.content.value;
    const languages = Array.from(languageInput.selectedOptions, option => option.value);
    const categories = Array.from(categoryInput.selectedOptions, option => option.value);
    if (!languages.every(isAdLanguage) || !categories.every(isAdCategory)) return;
    const requireCategory = categories.length > 0 && form.elements.categoryMode.value === 'only';
    if (!adSizes.includes(size) || !Object.hasOwn(adContent, content)) return;
    const attempt = generation;
    generateButton.disabled = true;
    generateButton.textContent = 'Checking your profile…';
    try {
        let moderation;
        try { moderation = readModeration(); }
        catch (error) {
            if (attempt === generation) {
                status.dataset.state = 'error';
                status.textContent = error.message;
            }
            return;
        }
        if (attempt !== generation) return;
        const ready = await paymentReady(appKey);
        if (attempt !== generation) return;
        if (!ready) {
            status.dataset.state = 'error';
            status.textContent = 'Check the payment details under your app’s public key.';
            keyInput.focus();
            return;
        }
        generateButton.textContent = 'Generating code…';
        const {file, integrity} = await embedIntegrity();
        if (attempt !== generation) return;
        const scriptUrl = new URL(file, import.meta.url).href;
        const id = 'nostrads-' + Array.from(crypto.getRandomValues(new Uint8Array(8)), byte => byte.toString(16).padStart(2, '0')).join('');
        const settings = {id, scriptUrl, integrity, appKey, ...moderation, size, content, languages, categories, requireCategory};
        code.textContent = embedCode(settings);
        status.dataset.state = 'success';
        status.textContent = 'Your code is ready to copy.';
        result.hidden = false;
        const frame = document.createElement('iframe');
        frame.title = 'Website demo preview';
        frame.height = Number(size.split('x')[1]) + 32;
        frame.addEventListener('load', () => {
            if (attempt !== generation || !frame.isConnected) return;
            const doc = frame.contentDocument;
            const template = doc.createElement('template');
            template.innerHTML = embedCode({...settings, network: 'demo'});
            const original = template.content.querySelector('script');
            const loader = doc.createElement('script');
            for (const {name, value} of original.attributes) loader.setAttribute(name, value);
            original.replaceWith(loader);
            doc.body.replaceChildren(template.content);
        }, {once: true});
        // Firefox can reject same-origin nested frames in srcdoc under CSP 'self'.
        frame.src = new URL('./embed-preview.html', import.meta.url).href;
        preview.replaceChildren(frame);
        watchPreview(frame, attempt, Boolean(moderation.moderatorKey));
    } catch (_) {
        if (attempt !== generation) return;
        status.dataset.state = 'error';
        status.textContent = 'Could not generate the website code. Check the npub and try again in a moment.';
    } finally {
        if (attempt === generation) {
            generateButton.disabled = false;
            generateButton.textContent = 'Generate code for my website';
        }
    }
});

copyButton.addEventListener('click', async () => {
    if (!code.textContent) return;
    try {
        await navigator.clipboard.writeText(code.textContent);
        copyButton.textContent = 'Copied';
    } catch (_) {
        const range = document.createRange();
        range.selectNodeContents(code);
        const selection = window.getSelection();
        selection.removeAllRanges();
        selection.addRange(range);
        const copied = document.execCommand('copy');
        copyButton.textContent = copied ? 'Copied' : 'Code selected — copy it';
    }
});
