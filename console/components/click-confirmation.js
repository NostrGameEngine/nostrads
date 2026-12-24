import {safeLinkUrl} from '../ad-render.js?v=42f072a894b4b539e0221fada9b8b9f8116df2b9';

export function confirmationEndpoint(profile) {
    const capability = profile?.['nostrads:click_confirmation'];
    if (!safeLinkUrl(capability?.url)) return null;
    const url = new URL(capability.url);
    return url.pathname === '/confirm' && !url.search && !url.hash ? url.href : null;
}

function secretName(bidId) {
    return 'NOSTRADS_CONFIRMATION_SECRET_' + bidId.slice(0, 24).toUpperCase();
}

function randomId() {
    return Array.from(crypto.getRandomValues(new Uint8Array(32)), byte => byte.toString(16).padStart(2, '0')).join('');
}

// New creatives reserve a public route while drafting. Existing installations with
// a shorter marker (or none) still use the original signed bid ID in the path.
function websiteRoute(link, bidId) {
    if (!safeLinkUrl(link)) throw new Error('Invalid landing page');
    const landing = new URL(link);
    const markers = landing.searchParams.getAll('nostrads_creative');
    if (markers.length > 1 || (markers.length && !/^(?:[0-9a-f]{32}|[0-9a-f]{64})$/.test(markers[0]))) {
        throw new Error('Invalid creative marker');
    }
    const marker = markers[0];
    const route = marker?.length === 64 ? marker : bidId;
    if (!/^[0-9a-f]{64}$/.test(route)) throw new Error('Invalid bid ID');
    const key = marker || landing.origin + landing.pathname;
    return [key, landing.origin + '/nostrads/confirm/' + route];
}

export function browserConfirmationSnippet(creatives) {
    const routes = creatives.map(({link, bidId}) => websiteRoute(link, bidId));
    if (!routes.length || new Set(routes.map(([key]) => key)).size !== routes.length) {
        throw new Error('Each creative needs a unique tracking link. Republish creatives with duplicate tracking links.');
    }
    routes.sort(([a], [b]) => a.localeCompare(b));
    const entries = JSON.stringify(Object.fromEntries(routes), null, 4).replaceAll('<', '\\u003c');
    const fallback = routes.some(([key]) => key.startsWith('https://'))
        ? 'markers[0] ?? (location.origin + location.pathname)' : 'markers[0]';
    return `<script>
(() => {
    const query = new URLSearchParams(location.search);
    const markers = query.getAll('nostrads_creative');
    const offers = query.getAll('nostrads_offer');
    if (offers.length !== 1 || !/^[0-9a-f]{64}$/.test(offers[0])) return;
    if (markers.length > 1 || (markers.length && !/^(?:[0-9a-f]{32}|[0-9a-f]{64})$/.test(markers[0]))) return;

    const routes = ${entries.replaceAll('\n', '\n    ')};
    const key = ${fallback};
    if (!Object.hasOwn(routes, key)) return;
    const target = routes[key];
    if (new URL(target).origin !== location.origin) return;

    fetch(target, {
        method: 'POST',
        mode: 'same-origin',
        redirect: 'error',
        keepalive: true,
        referrerPolicy: 'no-referrer',
        headers: {'Content-Type': 'application/json'},
        body: JSON.stringify({offer_id: offers[0]})
    }).catch(() => {});
})();
</script>`;
}

export function confirmationSnippet(language, endpoint, bidId, landingPage) {
    if (!/^[0-9a-f]{64}$/.test(bidId)) throw new Error('Invalid bid ID');
    const websitePath = new URL(websiteRoute(landingPage, bidId)[1]).pathname;
    if (!confirmationEndpoint({
        'nostrads:click_confirmation': {url: endpoint}
    })) throw new Error('Invalid campaign setup');
    const landing = new URL(landingPage);
    const variable = secretName(bidId);
    const suffix = bidId.slice(0, 24);
    const origin = JSON.stringify(landing.origin);
    const phpQuote = value => "'" + value.replaceAll('\\', '\\\\').replaceAll("'", "\\'") + "'";
    if (language === 'php') return `<?php
// Route POST ${websitePath} to this PHP file. Requires PHP cURL.
if (($_SERVER['REQUEST_METHOD'] ?? '') !== 'POST' ||
    ($_SERVER['HTTP_ORIGIN'] ?? '') !== ${phpQuote(landing.origin)}) {
    http_response_code(403);
    exit;
}
if (strtolower(trim(explode(';', $_SERVER['CONTENT_TYPE'] ?? '')[0])) !== 'application/json') {
    http_response_code(415);
    exit;
}
$raw = file_get_contents('php://input', false, null, 0, 257);
if ($raw === false || strlen($raw) > 256) {
    http_response_code(400);
    exit;
}
$offer = json_decode($raw, true)['offer_id'] ?? '';
if (!is_string($offer) || !preg_match('/^[0-9a-f]{64}$/D', $offer)) {
    http_response_code(400);
    exit;
}
function confirmNostrAdsClick_${suffix}($offer) {
    $secret = getenv('${variable}');
    if (!is_string($secret) || !preg_match('/^[0-9a-f]{64}$/D', $secret)) {
        throw new RuntimeException('Set ${variable} on the server');
    }
    for ($attempt = 0; $attempt < 3; $attempt++) {
        $timestamp = time();
        $bid = '${bidId}';
        $signature = hash_hmac('sha256', "nostrads-click\\n" . $bid . "\\n" . $offer . "\\n" . $timestamp, hex2bin($secret));
        $ch = curl_init(${phpQuote(endpoint)});
        curl_setopt_array($ch, [CURLOPT_POST => true, CURLOPT_RETURNTRANSFER => true,
            CURLOPT_CONNECTTIMEOUT => 3, CURLOPT_TIMEOUT => 5,
            CURLOPT_HTTPHEADER => ['Content-Type: application/json', 'X-NostrAds-Signature: ' . $signature],
            CURLOPT_POSTFIELDS => json_encode(['bid_id' => $bid, 'offer_id' => $offer, 'timestamp' => $timestamp])]);
        curl_exec($ch);
        $status = curl_getinfo($ch, CURLINFO_HTTP_CODE);
        curl_close($ch);
        if ($status === 200) return true;
        if ($status >= 400 && $status < 500 && $status !== 404 && $status !== 429) return false;
        if ($attempt < 2) sleep(1);
    }
    return false;
}
http_response_code(confirmNostrAdsClick_${suffix}($offer) ? 204 : 502);
?>`;

    const pythonHandler = `@app.post('${websitePath}')
def nostrads_click_endpoint_${suffix}():
    if request.headers.get('Origin') != ${origin}:
        return '', 403
    if not request.is_json:
        return '', 415
    raw = request.stream.read(257)
    if len(raw) > 256:
        return '', 413
    try:
        body = json.loads(raw)
    except (ValueError, UnicodeError):
        return '', 400
    offer = body.get('offer_id') if isinstance(body, dict) else None
    if not isinstance(offer, str) or not re.fullmatch(r'[0-9a-f]{64}', offer):
        return '', 400
    return '', 204 if confirm_nostrads_click_${suffix}(offer) else 502
`;
    if (language === 'python') return `# Flask: register after creating app. Install requests.
import hashlib, hmac, json, os, re, time
import requests
from flask import request

def confirm_nostrads_click_${suffix}(offer):
    secret = os.environ['${variable}']
    if not re.fullmatch(r'[0-9a-f]{64}', secret):
        raise ValueError('Invalid ${variable}')
    for attempt in range(3):
        timestamp = int(time.time())
        bid = '${bidId}'
        message = f'nostrads-click\\n{bid}\\n{offer}\\n{timestamp}'
        signature = hmac.new(bytes.fromhex(secret), message.encode(), hashlib.sha256).hexdigest()
        try:
            result = requests.post(${JSON.stringify(endpoint)},
                json={'bid_id': bid, 'offer_id': offer, 'timestamp': timestamp},
                headers={'X-NostrAds-Signature': signature}, timeout=5, allow_redirects=False)
            if result.status_code == 200:
                return True
            if 400 <= result.status_code < 500 and result.status_code not in (404, 429):
                return False
        except requests.RequestException:
            pass
        if attempt < 2:
            time.sleep(1)
    return False

${pythonHandler}`;
    if (language !== 'node') throw new Error('Unknown server language');
    return `// Express. Requires Node.js 20+.
app.post('${websitePath}', require('express').json({limit: 256}), async (req, res) => {
    if (req.get('Origin') !== ${origin}) return res.sendStatus(403);
    if (!req.is('application/json')) return res.sendStatus(415);
    const offer = req.body?.offer_id;
    if (typeof offer !== 'string' || !/^[0-9a-f]{64}$/.test(offer)) return res.sendStatus(400);
    try {
        return res.sendStatus(await confirmNostrAdsClick_${suffix}(offer) ? 204 : 502);
    } catch (error) {
        console.error('NostrAds confirmation unavailable');
        return res.sendStatus(503);
    }
});

async function confirmNostrAdsClick_${suffix}(offer) {
    const {createHmac} = require('node:crypto');
    const secret = process.env.${variable};
    if (!/^[0-9a-f]{64}$/.test(secret || '')) throw new Error('Set ${variable} on the server');
    const bid = '${bidId}';
    for (let attempt = 0; attempt < 3; attempt++) {
        const timestamp = Math.floor(Date.now() / 1000);
        const signature = createHmac('sha256', Buffer.from(secret, 'hex'))
            .update(\`nostrads-click\\n\${bid}\\n\${offer}\\n\${timestamp}\`).digest('hex');
        try {
            const result = await fetch(${JSON.stringify(endpoint)}, {
                method: 'POST', redirect: 'error', signal: AbortSignal.timeout(5000),
                headers: {'Content-Type': 'application/json', 'X-NostrAds-Signature': signature},
                body: JSON.stringify({bid_id: bid, offer_id: offer, timestamp})
            });
            if (result.ok) return true;
            if (result.status >= 400 && result.status < 500 && result.status !== 404 && result.status !== 429) return false;
        } catch (_) {}
        if (attempt < 2) await new Promise(resolve => setTimeout(resolve, 1000));
    }
    return false;
}`;
}

// Each creative owns its own marker, delegate and secret. Only the marker is public.
export function setupClickConfirmation(view, lifecycle, delegates, existingEvent, savedMarker) {
    const toggle = view.querySelector('[data-field="click-confirmation"]');
    const status = view.querySelector('[data-field="click-confirmation-status"]');
    const landing = view.querySelector('[name="link"]');
    let marker = /^[0-9a-f]{64}$/.test(savedMarker || '') ? savedMarker : randomId();
    let published = existingEvent;
    let endpoint;
    let secret;

    function linkWithMarker(link) {
        const url = new URL(link);
        url.searchParams.set('nostrads_creative', marker);
        url.searchParams.set('nostrads_offer', '$OFFER_ID');
        return url.href.replace('nostrads_offer=%24OFFER_ID', 'nostrads_offer=$OFFER_ID');
    }

    function update() {
        const profile = delegates.getSelectedProfile();
        const endpoint = confirmationEndpoint(profile);
        toggle.disabled = Boolean(published) || (!endpoint && !toggle.checked);
        status.dataset.state = endpoint ? 'available' : 'unavailable';
        if (endpoint) {
            status.textContent = 'Pay for a click after your website confirms the visit. Server setup is required.';
        } else if (delegates.isChecking()) {
            status.dataset.state = 'loading';
            status.textContent = 'Checking the delegate’s website confirmation settings…';
        } else if (toggle.checked && !published) {
            status.textContent = 'Choose a delegate with website confirmation or clear this checkbox before publishing.';
        } else if (profile) {
            status.textContent = 'Website confirmation is unavailable with this delegate. Select a delegate that offers it.';
        } else {
            status.textContent = 'Could not verify website confirmation. Check the delegate key or refresh its profile.';
        }
    }

    function validate() {
        if (!toggle.checked) return;
        const url = confirmationEndpoint(delegates.getSelectedProfile());
        if (!url) throw new Error('Choose a delegate that supports website click confirmation, or turn it off.');
        return url;
    }

    view.addEventListener('nostrads:delegate-selection', update);
    lifecycle.cleanup.push(() => {
        view.removeEventListener('nostrads:delegate-selection', update);
        secret = null;
    });
    toggle.addEventListener('change', update);
    update();
    return {
        validate,
        get marker() { return marker; },
        duplicate() { marker = randomId(); secret = null; },
        get enabled() { return toggle.checked; },
        get drafting() { return !published && toggle.checked; },
        get draftLink() {
            const url = safeLinkUrl(landing.value.trim());
            return url && linkWithMarker(url);
        },
        prepare(data) {
            endpoint = validate();
            secret = endpoint ? randomId() : null;
            data.confirmationSecret = secret;
            if (endpoint) data.link = linkWithMarker(data.link);
        },
        published(event) {
            published = event;
            toggle.disabled = true;
            return {event, endpoint, secret};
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

export function setupCampaignConfirmation(form, loadSecret, lookupEndpoint) {
    const field = name => form.querySelector('#' + name);
    const panel = field('confirmation-setup');
    const note = field('confirmation-draft');
    const browser = field('confirmation-browser');
    const html = field('confirmation-browser-code');
    const copyHtml = field('copy-confirmation-browser');
    const copyStatus = field('confirmation-copy-status');
    const server = field('confirmation-server');
    const selected = field('confirmation-creative');
    const language = field('confirmation-language');
    const code = field('confirmation-code');
    const password = field('confirmation-secret');
    const unlock = field('load-confirmation-setup');
    const status = field('confirmation-setup-status');
    const entries = new Map();
    const endpoints = new Map();
    let active = true;
    let loading = false;
    let offline = false;

    function renderServer() {
        const item = entries.get(selected.value);
        const ready = Boolean(item?.endpoint);
        const bidId = item?.event.id;
        field('website-endpoint').textContent = item?.target ?? '';
        field('delegate-endpoint').textContent = item?.endpoint ?? 'Looking up delegate…';
        code.textContent = ready ? confirmationSnippet(language.value, item.endpoint, bidId, item.link) : '';
        code.parentElement.hidden = field('copy-confirmation-code').hidden = !ready;
        field('confirmation-secret-label').textContent = item ? secretName(bidId) : '';
        password.value = item?.secret ?? '';
        password.hidden = field('copy-confirmation-secret').hidden = !password.value;
        unlock.hidden = Boolean(password.value);
        unlock.disabled = !item || item.unlocking;
    }

    async function selectCreative() {
        const item = entries.get(selected.value);
        status.textContent = '';
        renderServer();
        if (!item || item.endpoint) return;
        const key = item.event.tags?.find(tag => tag[0] === 'D')?.[1];
        try {
            if (!key) throw new Error();
            if (!endpoints.has(key)) endpoints.set(key, lookupEndpoint(key));
            item.endpoint = await endpoints.get(key);
            if (!item.endpoint) throw new Error();
            if (active && entries.get(selected.value) === item) renderServer();
        } catch (_) {
            endpoints.delete(key);
            if (active && entries.get(selected.value) === item) {
                field('delegate-endpoint').textContent = 'Unavailable';
                status.textContent = 'Could not load this delegate’s confirmation endpoint. Reopen server setup to retry.';
            }
        }
    }

    function add({event, endpoint, secret}) {
        if (entries.has(event.id)) return;
        const content = JSON.parse(event.content);
        if (content.click_confirmation !== true) return;
        if (!/^[0-9a-f]{64}$/.test(event.id)) throw new Error('Invalid bid ID');
        const link = content.link;
        const target = websiteRoute(link, event.id)[1];
        entries.set(event.id, {event, link, target, endpoint, secret});
    }

    function updateOptions() {
        const prior = selected.value;
        const options = Array.from(entries.values(), ({event, link}, i) => {
            const title = JSON.parse(event.content).description || 'Creative';
            return new Option(`${i + 1}. ${title} · ${new URL(link).host} · ${event.id.slice(0, 8)}`, event.id);
        });
        selected.replaceChildren(...options);
        if (entries.has(prior)) selected.value = prior;
        selected.hidden = field('confirmation-creative-label').hidden = options.length < 2;
        server.hidden = !options.length;
        if (server.open) selectCreative();
        else renderServer();
    }

    function refresh(cards) {
        const creatives = Array.from(entries.values(), item => ({bidId:item.event.id, link:item.link}));
        const drafts = cards.filter(card => card.confirmation.drafting);
        let missing = 0;
        for (const draft of drafts) {
            const link = draft.confirmation.draftLink;
            if (link) creatives.push({link});
            else missing++;
        }
        panel.hidden = !creatives.length && !missing && !loading;
        let script = '';
        let message = '';
        if (creatives.length) {
            try {
                script = browserConfirmationSnippet(creatives);
            } catch (error) {
                message = error.message;
            }
        }
        if (loading) message = 'Loading campaign creatives…';
        else if (missing) message = 'Enter an HTTPS landing page for each creative that requires confirmation.';
        else if (!message && drafts.length) message = 'You can copy the HTML now. Publish your creatives to finish server setup.';
        if (offline) message += ' Could not refresh the campaign. Check your saved creatives before installing the script.';
        note.textContent = message;
        note.hidden = !message;
        field('confirmation-count').textContent = `${creatives.length} ${creatives.length === 1 ? 'creative' : 'creatives'}`;
        browser.hidden = !script;
        copyHtml.disabled = loading || Boolean(missing) || !script;
        if (html.textContent !== script || copyHtml.disabled) {
            html.textContent = script;
            copyStatus.textContent = '';
        }
    }

    server.addEventListener('toggle', () => { if (server.open) selectCreative(); });
    selected.addEventListener('change', selectCreative);
    language.addEventListener('change', renderServer);
    unlock.addEventListener('click', async () => {
        const item = entries.get(selected.value);
        if (!item || item.unlocking) return;
        item.unlocking = true;
        unlock.disabled = true;
        status.textContent = '';
        try {
            const result = await loadSecret(item.event);
            if (active) item.secret = result.secret;
        } catch (error) {
            if (active && entries.get(selected.value) === item) status.textContent = error.message;
        } finally {
            item.unlocking = false;
            if (active) renderServer();
        }
    });
    copyHtml.addEventListener('click', () => copy(html, copyStatus, 'HTML copied.'));
    field('copy-confirmation-secret').addEventListener('click', () => copy(password, status, 'Secret copied.'));
    field('copy-confirmation-code').addEventListener('click', () => copy(code, status, 'Server code copied.'));

    return {
        refresh,
        loading() { loading = true; },
        exclude(id) { entries.delete(id); updateOptions(); },
        include(event) {
            add({event});
            updateOptions();
        },
        restore(events, failed) {
            loading = false;
            offline = failed;
            for (const event of events) {
                try { add({event}); }
                catch (_) { offline = true; }
            }
            updateOptions();
        },
        publish(setup, replacedId) {
            if (replacedId) entries.delete(replacedId);
            add(setup);
            updateOptions();
        },
        show() { panel.scrollIntoView({block:'start'}); },
        dispose() {
            active = false;
            entries.clear();
            endpoints.clear();
            password.value = '';
        }
    };
}
