import {safeLinkUrl} from '../ad-render.js';

export function confirmationEndpoint(profile) {
    const capability = profile?.['nostrads:click_confirmation'];
    if (capability?.version !== 1 || !safeLinkUrl(capability.url)) return null;
    const url = new URL(capability.url);
    return url.pathname === '/v1/confirm' && !url.search && !url.hash ? url.href : null;
}

function websiteConfirmationPath(bidId) {
    if (!/^[0-9a-f]{64}$/.test(bidId)) throw new Error('Invalid campaign ID');
    return '/nostrads/confirm/' + bidId;
}

export function browserConfirmationSnippet(bidId = null) {
    const path = bidId === null ? '/nostrads/confirm/CAMPAIGN_ID' : websiteConfirmationPath(bidId);
    return `<script>
(() => {
    const offers = new URLSearchParams(location.search).getAll('nostrads_offer');
    if (offers.length !== 1 || !/^[0-9a-f]{64}$/.test(offers[0])) return;

    fetch(new URL('${path}', location.origin), {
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

export function confirmationSnippet(language, endpoint, bidId, landingPage, mode = 'server') {
    const websitePath = websiteConfirmationPath(bidId);
    if (!confirmationEndpoint({
        'nostrads:click_confirmation': {version: 1, url: endpoint}
    })) throw new Error('Invalid campaign setup');
    const landing = new URL(landingPage);
    const origin = JSON.stringify(landing.origin);
    const fromBrowser = mode === 'browser';
    const phpQuote = value => "'" + value.replaceAll('\\', '\\\\').replaceAll("'", "\\'") + "'";
    const phpInput = fromBrowser ? `// Route POST ${websitePath} to this PHP file. Requires PHP cURL.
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
` : `// Run on your landing page after accepting the request. Requires PHP cURL.
$offer = $_GET['nostrads_offer'] ?? '';
if (($_SERVER['REQUEST_METHOD'] ?? '') !== 'GET' || !is_string($offer) || !preg_match('/^[0-9a-f]{64}$/D', $offer)) return;
`;
    if (language === 'php') return `<?php
${phpInput}function confirmNostrAdsClick($offer) {
    $secret = getenv('NOSTRADS_CONFIRMATION_SECRET');
    if (!is_string($secret) || !preg_match('/^[0-9a-f]{64}$/D', $secret)) {
        throw new RuntimeException('Set NOSTRADS_CONFIRMATION_SECRET on the server');
    }
    for ($attempt = 0; $attempt < 3; $attempt++) {
        $timestamp = time();
        $bid = '${bidId}';
        $signature = hash_hmac('sha256', "nostrads-click-v1\\n" . $bid . "\\n" . $offer . "\\n" . $timestamp, hex2bin($secret));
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
${fromBrowser ? 'http_response_code(confirmNostrAdsClick($offer) ? 204 : 502);' : 'confirmNostrAdsClick($offer);'}
?>`;

    const pythonHandler = fromBrowser ? `@app.post('${websitePath}')
def nostrads_click_endpoint():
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
    return '', 204 if confirm_nostrads_click(offer) else 502
` : `@app.after_request
def nostrads_landing_response(response):
    offer = request.args.get('nostrads_offer', '')
    if request.method == 'GET' and request.path == ${JSON.stringify(landing.pathname)} and response.status_code < 400 and re.fullmatch(r'[0-9a-f]{64}', offer):
        confirm_nostrads_click(offer)
    return response
`;
    if (language === 'python') return `# Flask: register after creating app. Install requests.
import hashlib, hmac, os, re, time
${fromBrowser ? 'import json\n' : ''}import requests
from flask import request

def confirm_nostrads_click(offer):
    secret = os.environ['NOSTRADS_CONFIRMATION_SECRET']
    if not re.fullmatch(r'[0-9a-f]{64}', secret):
        raise ValueError('Invalid NOSTRADS_CONFIRMATION_SECRET')
    for attempt in range(3):
        timestamp = int(time.time())
        bid = '${bidId}'
        message = f'nostrads-click-v1\\n{bid}\\n{offer}\\n{timestamp}'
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
    const nodeHandler = fromBrowser ? `app.post('${websitePath}', require('express').json({limit: 256}), async (req, res) => {
    if (req.get('Origin') !== ${origin}) return res.sendStatus(403);
    if (!req.is('application/json')) return res.sendStatus(415);
    const offer = req.body?.offer_id;
    if (typeof offer !== 'string' || !/^[0-9a-f]{64}$/.test(offer)) return res.sendStatus(400);
    try {
        return res.sendStatus(await confirmNostrAdsClick(offer) ? 204 : 502);
    } catch (error) {
        console.error('NostrAds confirmation unavailable');
        return res.sendStatus(503);
    }
});` : `// Register before your landing-page route.
app.use((req, res, next) => {
    const offer = req.query.nostrads_offer;
    if (req.method === 'GET' && req.path === ${JSON.stringify(landing.pathname)} && typeof offer === 'string' && /^[0-9a-f]{64}$/.test(offer)) {
        res.once('finish', () => {
            if (res.statusCode < 400) confirmNostrAdsClick(offer).then(confirmed => {
                if (!confirmed) console.error('NostrAds confirmation unavailable');
            }).catch(() => console.error('NostrAds confirmation unavailable'));
        });
    }
    next();
});`;
    return `// Express. Requires Node.js 20+.
const {createHmac} = require('node:crypto');
${nodeHandler}

async function confirmNostrAdsClick(offer) {
    const secret = process.env.NOSTRADS_CONFIRMATION_SECRET;
    if (!/^[0-9a-f]{64}$/.test(secret || '')) throw new Error('Set NOSTRADS_CONFIRMATION_SECRET on the server');
    const bid = '${bidId}';
    for (let attempt = 0; attempt < 3; attempt++) {
        const timestamp = Math.floor(Date.now() / 1000);
        const signature = createHmac('sha256', Buffer.from(secret, 'hex'))
            .update(\`nostrads-click-v1\\n\${bid}\\n\${offer}\\n\${timestamp}\`).digest('hex');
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

export function setupClickConfirmation(view, lifecycle, delegates, loadSetup, existingEvent) {
    const toggle = view.querySelector('#click-confirmation');
    const status = view.querySelector('#click-confirmation-status');
    const details = view.querySelector('#confirmation-setup');
    const secretField = view.querySelector('#confirmation-secret');
    const language = view.querySelector('#confirmation-language');
    const code = view.querySelector('#confirmation-code');
    const setupStatus = view.querySelector('#confirmation-setup-status');
    const copyCode = view.querySelector('#copy-confirmation-code');
    const copySecret = view.querySelector('#copy-confirmation-secret');
    const integration = view.querySelector('#confirmation-integration');
    const browserSetup = view.querySelector('#confirmation-browser');
    const browserCode = view.querySelector('#confirmation-browser-code');
    const browserCopy = view.querySelector('#copy-confirmation-browser');
    const browserNote = view.querySelector('#confirmation-browser-note');
    const serverSetup = view.querySelector('#confirmation-server');
    let secret;
    let pendingSecret;
    const readonly = Boolean(view.querySelector('#submit')?.hidden || view.querySelector('#submit')?.style.display === 'none');
    let published = readonly ? existingEvent : null;
    let publishingEndpoint;
    let setupEndpoint;
    const publishedEndpoint = () => confirmationEndpoint(delegates.getProfile(
        published?.tags?.find(tag => tag[0] === 'D')?.[1] || '')) || setupEndpoint;
    function renderCode() {
        const endpoint = published && publishedEndpoint();
        const fromBrowser = integration.value === 'browser';
        const live = Boolean(published && JSON.parse(published.content).click_confirmation);
        browserSetup.hidden = !fromBrowser;
        browserCode.textContent = fromBrowser ? browserConfirmationSnippet(live ? published.id : null) : '';
        browserCopy.disabled = !live;
        browserNote.textContent = live
            ? 'Paste this script on your landing page and install the matching endpoint below.'
            : 'Publish the campaign to fill in its ID and copy the script.';
        serverSetup.hidden = !live;
        const ready = Boolean(secret && endpoint && live);
        code.textContent = ready
            ? confirmationSnippet(language.value, endpoint, published.id, JSON.parse(published.content).link, integration.value)
            : '';
        secretField.value = ready ? secret : '';
        copySecret.disabled = !ready;
        copyCode.hidden = !ready;
    }
    function update() {
        const profile = delegates.getSelectedProfile();
        const endpoint = confirmationEndpoint(profile);
        toggle.disabled = readonly || (!endpoint && !toggle.checked);
        status.dataset.state = endpoint ? 'available' : 'unavailable';
        if (endpoint) {
            status.textContent = 'Pay for a click after your website confirms the visit. Server setup is required.';
        } else if (toggle.checked && !readonly) {
            status.textContent = 'Choose a delegate with website confirmation or clear this checkbox before publishing.';
        } else if (profile) {
            status.textContent = 'Website confirmation is unavailable with this delegate. Select a delegate that offers it.';
        } else {
            status.textContent = 'Website confirmation becomes available when the selected delegate advertises support.';
        }
        const wasHidden = details.hidden;
        details.hidden = !(toggle.checked || (published && JSON.parse(published.content).click_confirmation));
        if (wasHidden && !details.hidden && !readonly) details.open = true;
        renderCode();
    }
    view.addEventListener('nostrads:delegate-selection', update);
    lifecycle.cleanup.push(() => {
        view.removeEventListener('nostrads:delegate-selection', update);
        secret = null;
        pendingSecret = null;
        secretField.value = '';
        code.textContent = '';
        browserCode.textContent = '';
    });
    toggle.addEventListener('change', update);
    language.disabled = false;
    language.addEventListener('change', renderCode);
    integration.addEventListener('change', renderCode);
    view.querySelector('#load-confirmation-setup').addEventListener('click', async () => {
        const target = published;
        try {
            if (!published) throw new Error('Publish the campaign first.');
            if (!secret) {
                const result = await loadSetup(target);
                if (!lifecycle.active || published?.id !== target?.id) return;
                secret = result.secret;
            }
            renderCode();
            if (!publishedEndpoint()) throw new Error('The delegate has not published its confirmation endpoint.');
            setupStatus.textContent = '';
        } catch (error) { setupStatus.textContent = error.message; }
    });
    copySecret.addEventListener('click', async () => {
        try {
            if (!secret) return;
            if (navigator.clipboard) await navigator.clipboard.writeText(secret);
            else {
                secretField.type = 'text';
                secretField.select();
                if (!document.execCommand('copy')) throw new Error('Clipboard unavailable');
                secretField.type = 'password';
            }
            setupStatus.textContent = 'Secret copied.';
        }
        catch (_) { setupStatus.textContent = 'Select the secret and copy it manually.'; }
    });
    copyCode.addEventListener('click', async () => {
        try { await navigator.clipboard.writeText(code.textContent); setupStatus.textContent = 'Code copied.'; }
        catch (_) { setupStatus.textContent = 'Select the code and copy it manually.'; }
    });
    browserCopy.addEventListener('click', async () => {
        try {
            await navigator.clipboard.writeText(browserCode.textContent);
            setupStatus.textContent = 'Script copied.';
        } catch (_) {
            setupStatus.textContent = 'Select the script and copy it manually.';
        }
    });
    update();
    return {
        beforePublish() {
            if (!toggle.checked) { pendingSecret = null; return null; }
            publishingEndpoint = confirmationEndpoint(delegates.getSelectedProfile());
            if (!publishingEndpoint) throw new Error('Choose a delegate that supports website click confirmation, or turn it off.');
            pendingSecret = Array.from(crypto.getRandomValues(new Uint8Array(32)), value => value.toString(16).padStart(2, '0')).join('');
            return pendingSecret;
        },
        published(event) {
            published = event;
            setupEndpoint = publishingEndpoint;
            secret = pendingSecret;
            pendingSecret = null;
            if (!JSON.parse(event.content).click_confirmation) return false;
            details.hidden = false;
            details.open = true;
            renderCode();
            setupStatus.textContent = 'Campaign published. Complete the website setup below to enable payments.';
            details.scrollIntoView({behavior: 'smooth', block: 'start'});
            return true;
        }
    };
}
