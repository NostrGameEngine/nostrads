import {safeLinkUrl} from '../ad-render.js?v=8c29b6a2ade158e09d4d2ed61cca78428474d10f';

export function confirmationEndpoint(profile) {
    const endpoint = profile?.['nostrads:interaction_confirmation']?.url;
    if (!safeLinkUrl(endpoint) || !/^https:\/\/[^/]/i.test(endpoint)) return null;
    // Keep the advertised path intact. Browsers silently resolve dot segments.
    if (/[?#\\\s]/.test(endpoint) || /^https:\/\/[^/]*@/i.test(endpoint) ||
        /\/(?:\.|%2e){1,2}(?:\/|$)/i.test(endpoint)) return null;
    return endpoint;
}

function randomId() {
    return Array.from(crypto.getRandomValues(new Uint8Array(32)), byte => byte.toString(16).padStart(2, '0')).join('');
}

const hex = /^[0-9a-f]{64}$/;
const tag = (event, name) => event.tags?.find(row => row[0] === name)?.[1];
const literal = value => JSON.stringify(value).replaceAll('<', '\\u003c');

export function browserConfirmationSnippet(author, creatives) {
    if (!hex.test(author) || !creatives.length) throw new Error('Missing advertiser or creative.');
    const routes = new Map();
    for (const {d, endpoint, secret, mode} of creatives) {
        if (typeof d !== 'string' || !d.trim() || d.length > 256 || routes.has(d) || !hex.test(secret) ||
            !confirmationEndpoint({'nostrads:interaction_confirmation': {url:endpoint}})) {
            throw new Error('Check each creative’s identifier and delegate.');
        }
        // Never serialize the server credential into a public script.
        routes.set(d, mode === 'server' ? {url:serverPath(d)} : {url:endpoint, secret});
    }
    const entries = JSON.stringify([...routes].sort(([a],[b]) => a < b ? -1 : a > b ? 1 : 0), null, 2).replaceAll('<', '\\u003c').replaceAll('\n', '\n    ');
    return `<script>
(() => {
    const params = new URLSearchParams(location.hash.slice(1));
    const read = key => {
        const values = params.getAll('nostrads-bid-' + key);
        return values.length === 1 ? values[0] : null;
    };
    const author = read('author');
    const d = read('d');
    const offer_id = read('offer');
    if (author !== ${literal(author)} || !/^[0-9a-f]{64}$/.test(offer_id || '')) return;
    const routes = new Map(${entries});
    const route = routes.get(d);
    if (!route) return;
    const body = {author, d, offer_id};
    if (route.secret) body.secret = route.secret;
    fetch(new URL(route.url, location.origin), {
        method: 'POST', redirect: 'error', keepalive: true,
        credentials: route.secret ? 'omit' : 'same-origin',
        referrerPolicy: 'no-referrer',
        headers: {'Content-Type': 'application/json'},
        body: JSON.stringify(body)
    }).catch(() => {});
})();
</script>`;
}

// Encode the public identifier only. Never derive paths or names from the secret.
function suffix(d) {
    return Array.from(new TextEncoder().encode(d), b => b.toString(16).padStart(2, '0')).join('');
}
const serverPath = d => '/nostrads/confirm/' + suffix(d);
const secretName = d => 'NOSTRADS_SECRET_' + suffix(d).toUpperCase();

export function confirmationSnippet(language, author, {d, endpoint, link}) {
    const path = serverPath(d);
    const origin = literal(new URL(link).origin);
    const variable = secretName(d);
    const target = literal(endpoint);
    const expected = literal(d);
    if (language === 'python') return `import os, re, requests
from flask import request, abort

@app.post('${path}')
def confirm_${suffix(d)}():
    data = request.get_json()
    if request.headers.get('Origin') != ${origin} or not isinstance(data, dict):
        abort(403)
    offer = data.get('offer_id')
    if data.get('author') != '${author}' or data.get('d') != ${expected} or not isinstance(offer, str) or not re.fullmatch('[a-f0-9]{64}', offer):
        abort(400)
    # Verify the conversion here, or save this offer and send after checkout.
    result = requests.post(${target}, timeout=10, allow_redirects=False, json={
        'author': '${author}', 'd': ${expected}, 'offer_id': offer,
        'secret': os.environ['${variable}']
    })
    return '', 204 if result.status_code == 200 else 502`;
    if (language === 'php') {
        const quote = value => "'" + value.replaceAll('\\','\\\\').replaceAll("'", "\\'") + "'";
        return `<?php
// Route POST ${path} to this file.
$data = json_decode(file_get_contents('php://input'), true);
$offer = $data['offer_id'] ?? '';
if ($_SERVER['REQUEST_METHOD'] !== 'POST' || ($_SERVER['HTTP_ORIGIN'] ?? '') !== ${quote(new URL(link).origin)} ||
    ($data['author'] ?? '') !== '${author}' || ($data['d'] ?? '') !== ${quote(d)} ||
    !is_string($offer) || !preg_match('/^[0-9a-f]{64}$/D', $offer)) {
    http_response_code(400);
    exit;
}
// Verify the conversion here, or save this offer and send after checkout.
$ch = curl_init(${quote(endpoint)});
curl_setopt_array($ch, [
    CURLOPT_POST => true, CURLOPT_TIMEOUT => 10, CURLOPT_RETURNTRANSFER => true,
    CURLOPT_HTTPHEADER => ['Content-Type: application/json'],
    CURLOPT_POSTFIELDS => json_encode(['author' => '${author}', 'd' => ${quote(d)},
        'offer_id' => $offer, 'secret' => getenv('${variable}')])
]);
curl_exec($ch);
http_response_code(curl_getinfo($ch, CURLINFO_HTTP_CODE) === 200 ? 204 : 502);`;
    }
    return `app.post('${path}', express.json({limit:'2kb'}), async (req, res) => {
    const {author, d, offer_id} = req.body || {};
    if (req.get('Origin') !== ${origin} || author !== '${author}' || d !== ${expected} ||
        typeof offer_id !== 'string' || !/^[0-9a-f]{64}$/.test(offer_id)) return res.sendStatus(400);
    // Verify the conversion here, or save this offer and send after checkout.
    const secret = process.env.${variable};
    if (!secret) return res.sendStatus(503);
    try {
        const response = await fetch(${target}, {
            method:'POST', redirect:'error', signal:AbortSignal.timeout(10000),
            headers:{'Content-Type':'application/json'},
            body:JSON.stringify({author, d, offer_id, secret})
        });
        res.sendStatus(response.ok ? 204 : 502);
    } catch { res.sendStatus(502); }
});`;
}

export function setupClickConfirmation(view, lifecycle, delegates, context) {
    const field = name => view.querySelector('[data-field="' + name + '"]');
    const toggle = field('click-confirmation');
    const status = field('click-confirmation-status');
    const method = field('confirmation-method');
    const rotate = field('rotate-secret');
    const hint = field('confirmation-hint');
    const landing = view.querySelector('[name="link"]');
    const delegate = view.querySelector('[name="delegate"]');
    const stored = context.stored?.data;
    const saved = stored?.confirmation;
    let d = stored?.adId || (['edit','resume','see'].includes(context.mode) && tag(context.event, 'd')) || randomId();
    let published = context.mode === 'see';
    let selected = delegate.value.trim();
    // Keep an existing integration intact while its signer is still unlocking.
    const existing = context.deferSettings && context.content.interaction_confirmation &&
        tag(context.event, 'k') === 'interaction';
    let restoring = Boolean(existing);
    let secret = existing ? null : saved?.secret || randomId();
    let mode = saved?.mode === 'server' ? 'server' : 'browser';
    method.value = mode;

    function update() {
        const endpoint = confirmationEndpoint(delegates.getSelectedProfile());
        const windowField = view.querySelector('.conversion-window');
        windowField.hidden = !toggle.checked;
        windowField.querySelector('input').disabled = published || !toggle.checked;
        view.querySelector('.confirmation-method').hidden = !toggle.checked || published;
        toggle.disabled = published || (!endpoint && !toggle.checked);
        status.dataset.state = endpoint ? 'available' : 'unavailable';
        status.textContent = endpoint ? 'Pay only when your website confirms an interaction.'
            : delegates.isChecking() ? 'Checking the delegate…'
            : 'Website confirmation is unavailable. Choose a delegate that supports it.';
        if (selected !== delegate.value.trim()) {
            selected = delegate.value.trim();
            restoring = false;
            secret = randomId();
        }
        method.disabled = !secret;
        rotate.disabled = restoring;
        if (!secret) hint.textContent = restoring ? 'Restoring your website settings…'
            : 'Could not unlock the original secret. Retry with your signer or regenerate the secret and update your website.';
        else hint.textContent = mode === 'server' ? 'Keep the secret on your server and decide when to confirm.'
            : 'No backend needed. Anyone who can read the HTML can use this secret.';
    }
    function regenerate() {
        secret = randomId();
        update();
        hint.textContent = 'Save and publish to activate the new secret. Update the integration on your website.';
        toggle.dispatchEvent(new Event('input',{bubbles:true}));
    }
    rotate.onclick = () => {
        if (confirm('Generate a new secret? Your old integration will stop working after publication.')) regenerate();
    };
    method.onchange = () => {
        if (!confirm('Switch confirmation method and generate a new secret? Save and publish to apply this change.')) {
            method.value = mode;
            return;
        }
        mode = method.value;
        regenerate();
    };
    function validate() {
        const url = new URL(landing.value);
        if (landing.value.includes('$OFFER_ID') || decodeURIComponent(url.hash).includes('nostrads-bid-')) {
            throw new Error('Use the original landing URL without tracking fields.');
        }
        if (toggle.checked && !secret) throw new Error('Unlock or regenerate the website confirmation secret before publishing.');
        if (toggle.checked && !confirmationEndpoint(delegates.getSelectedProfile())) {
            throw new Error('Choose a delegate that supports website confirmation, or turn it off.');
        }
    }
    function snapshot() {
        if (toggle.checked && !secret) throw new Error('Unlock or regenerate the website confirmation secret before saving.');
        return toggle.checked ? {secret,mode} : null;
    }
    function info() {
        return {d, mode, secret, pending:restoring, failed:!secret && !restoring,
            link:landing.value.trim(), endpoint:confirmationEndpoint(delegates.getSelectedProfile())};
    }
    view.addEventListener('nostrads:delegate-selection', update);
    lifecycle.cleanup.push(() => {
        view.removeEventListener('nostrads:delegate-selection', update);
        secret = null;
    });
    toggle.addEventListener('change', update);
    update();
    return {
        validate, snapshot, info,
        restore(settings) {
            if (secret) return;
            restoring = false;
            if (settings?.secret) {
                secret = settings.secret;
                mode = settings.mode;
                method.value = mode;
            }
            update();
        },
        get d() { return d; },
        duplicate() { d = randomId(); secret = randomId(); restoring = false; update(); },
        get enabled() { return toggle.checked; },
        get drafting() { return !published && toggle.checked; },
        prepare(data) {
            validate();
            data.adId = d;
            data.confirmationSecret = toggle.checked ? secret : null;
            data.confirmationMode = mode;
        },
        published(event) {
            published = true;
            update();
            return {...info(), event};
        }
    };
}

async function copy(element, feedback, message) {
    const password = element.type === 'password';
    const value = password ? element.value : element.textContent;
    if (!value) return;
    try {
        await navigator.clipboard.writeText(value);
    } catch (_) {
        // HTTP LAN previews may lack the async Clipboard API.
        try {
            if (password) {
                element.type = 'text';
                element.select();
            } else {
                const range = document.createRange();
                range.selectNodeContents(element);
                const selection = window.getSelection();
                selection.removeAllRanges();
                selection.addRange(range);
            }
            if (!document.execCommand('copy')) throw new Error('Clipboard unavailable');
        } catch (_) {
            feedback.textContent = 'Copy failed. Select the text and copy it manually.';
            return;
        } finally {
            if (password) element.type = 'password';
        }
    }
    feedback.textContent = message;
}

export function setupCampaignConfirmation(form, author, loadSecret, lookupEndpoint) {
    const field = name => form.querySelector('#' + name);
    const panel = field('confirmation-setup');
    const note = field('confirmation-draft');
    const html = field('confirmation-browser-code');
    const copyHtml = field('copy-confirmation-browser');
    const copyStatus = field('confirmation-copy-status');
    const server = field('confirmation-server');
    const selected = field('confirmation-creative');
    const language = field('confirmation-language');
    const code = field('confirmation-code');
    const password = field('confirmation-secret');
    const status = field('confirmation-setup-status');
    const entries = new Map();
    const endpoints = new Map();
    let active = true;
    let loading = false;
    let offline = false;
    let cards = [];
    let servers = [];

    function renderServer() {
        const item = servers.find(item => item.d === selected.value);
        server.hidden = !item;
        password.value = item?.secret || '';
        field('website-endpoint').textContent = item ? serverPath(item.d) : '';
        field('delegate-endpoint').textContent = item?.endpoint || '';
        field('confirmation-secret-label').textContent = item ? secretName(item.d) : '';
        code.textContent = item ? confirmationSnippet(language.value, author, item) : '';
        field('copy-confirmation-code').hidden = !item;
        status.textContent = '';
    }
    function refresh(next = cards) {
        cards = next;
        const enabled = cards.filter(card => card.confirmation.drafting);
        const items = [...entries.values(), ...enabled.map(card => card.confirmation.info())];
        panel.hidden = !items.length && !loading;
        field('confirmation-count').textContent = items.length + (items.length === 1 ? ' creative' : ' creatives');
        let script = '';
        let message = '';
        if (loading || items.some(item => item.pending)) message = 'Loading campaign settings…';
        else if (items.some(item => item.failed)) message = 'Unable to unlock this campaign. Check your signer and delegate, then reopen it.';
        else if (items.some(item => !safeLinkUrl(item.link))) message = 'Enter an HTTPS landing page for each creative.';
        else if (items.length) {
            try {
                script = browserConfirmationSnippet(author, items);
                if (enabled.some(card => !card.syncedLive || card.view.dataset.edited)) message = 'You can copy the HTML now. Save and publish to activate your changes.';
            } catch (error) { message = error.message; }
        }
        if (offline) message += ' Check your relays before installing this script. Some creatives may be missing.';
        note.textContent = message;
        note.hidden = !message;
        field('confirmation-browser').hidden = !script;
        copyHtml.disabled = !script;
        if (html.textContent !== script) {
            html.textContent = script;
            copyStatus.textContent = '';
        }
        servers = script ? items.filter(item => item.mode === 'server') : [];
        const prior = selected.value;
        selected.replaceChildren(...servers.map(item => new Option(new URL(item.link).host + ' · ' + item.d, item.d)));
        if (servers.some(item => item.d === prior)) selected.value = prior;
        selected.hidden = field('confirmation-creative-label').hidden = servers.length < 2;
        renderServer();
    }
    function add({event, endpoint, secret, mode}) {
        if (entries.has(event.id) || event.pubkey !== author) return;
        const content = JSON.parse(event.content);
        if (content.interaction_confirmation !== true) return;
        const item = {d:tag(event,'d'), link:content.link, endpoint, secret, mode};
        entries.set(event.id,item);
        if (secret && endpoint) return;
        const key = tag(event,'D');
        item.pending = true;
        if (!endpoints.has(key)) endpoints.set(key, lookupEndpoint(key));
        Promise.all([loadSecret(event), endpoints.get(key)]).then(([setup, url]) => {
            if (active && entries.get(event.id) === item) Object.assign(item,setup,{endpoint:url});
        }).catch(() => { item.failed = true; }).finally(() => {
            item.pending = false;
            if (active) refresh();
        });
    }
    selected.onchange = language.onchange = renderServer;
    copyHtml.onclick = () => copy(html, copyStatus, 'HTML copied.');
    field('copy-confirmation-secret').onclick = () => copy(password, status, 'Secret copied.');
    field('copy-confirmation-code').onclick = () => copy(code, status, 'Server code copied.');
    return {
        refresh,
        loading() { loading = true; },
        exclude(id) { entries.delete(id); },
        include(event) { add({event}); },
        restore(events, failed) {
            loading = false;
            offline = failed;
            for (const event of events) add({event});
            refresh();
        },
        publish(setup, replacedId) {
            if (replacedId) entries.delete(replacedId);
            add(setup);
        },
        show() { panel.scrollIntoView({block:'start'}); },
        dispose() {
            active = false;
            entries.clear();
            endpoints.clear();
            html.textContent = password.value = '';
        }
    };
}
