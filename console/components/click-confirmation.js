import {safeLinkUrl} from '../ad-render.js';

export function confirmationEndpoint(profile) {
    const capability = profile?.['nostrads:click_confirmation'];
    if (!safeLinkUrl(capability?.url)) return null;
    const url = new URL(capability.url);
    return url.pathname === '/confirm' && !url.search && !url.hash ? url.href : null;
}

function websiteConfirmationPath(bidId) {
    if (!/^[0-9a-f]{64}$/.test(bidId)) throw new Error('Invalid bid ID');
    return '/nostrads/confirm/' + bidId;
}

function secretName(bidId) {
    return 'NOSTRADS_CONFIRMATION_SECRET_' + bidId.slice(0, 24).toUpperCase();
}

function creativeMarker(landingPage) {
    const value = new URL(landingPage).searchParams.get('nostrads_creative');
    return /^[0-9a-f]{32}$/.test(value) ? value : null;
}

export function browserConfirmationSnippet(bidId = null, landingPage = null) {
    const marker = landingPage && creativeMarker(landingPage);
    const path = bidId === null ? '/nostrads/confirm/BID_ID' : websiteConfirmationPath(bidId);
    return `<script>
(() => {
    const query = new URLSearchParams(location.search);
    ${marker ? `if (query.getAll('nostrads_creative').join() !== '${marker}') return;\n    ` : ''}const offers = query.getAll('nostrads_offer');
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
        'nostrads:click_confirmation': {url: endpoint}
    })) throw new Error('Invalid campaign setup');
    const landing = new URL(landingPage);
    const marker = creativeMarker(landingPage);
    const variable = secretName(bidId);
    const suffix = bidId.slice(0, 24);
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
${marker ? `if (($_GET['nostrads_creative'] ?? '') !== '${marker}') return;\n` : ''}$offer = $_GET['nostrads_offer'] ?? '';
if (($_SERVER['REQUEST_METHOD'] ?? '') !== 'GET' || !is_string($offer) || !preg_match('/^[0-9a-f]{64}$/D', $offer)) return;
`;
    if (language === 'php') return `<?php
${phpInput}function confirmNostrAdsClick_${suffix}($offer) {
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
${fromBrowser ? `http_response_code(confirmNostrAdsClick_${suffix}($offer) ? 204 : 502);` : `confirmNostrAdsClick_${suffix}($offer);`}
?>`;

    const pythonHandler = fromBrowser ? `@app.post('${websitePath}')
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
` : `@app.after_request
def nostrads_landing_response_${suffix}(response):
    ${marker ? `if request.args.getlist('nostrads_creative') != ['${marker}']:\n        return response\n    ` : ''}offer = request.args.get('nostrads_offer', '')
    if request.method == 'GET' and request.path == ${JSON.stringify(landing.pathname)} and response.status_code < 400 and re.fullmatch(r'[0-9a-f]{64}', offer):
        confirm_nostrads_click_${suffix}(offer)
    return response
`;
    if (language === 'python') return `# Flask: register after creating app. Install requests.
import hashlib, hmac, os, re, time
${fromBrowser ? 'import json\n' : ''}import requests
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
    const nodeHandler = fromBrowser ? `app.post('${websitePath}', require('express').json({limit: 256}), async (req, res) => {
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
});` : `// Register before your landing-page route.
app.use((req, res, next) => {
    ${marker ? `if (req.query.nostrads_creative !== '${marker}') return next();\n    ` : ''}const offer = req.query.nostrads_offer;
    if (req.method === 'GET' && req.path === ${JSON.stringify(landing.pathname)} && typeof offer === 'string' && /^[0-9a-f]{64}$/.test(offer)) {
        res.once('finish', () => {
            if (res.statusCode < 400) confirmNostrAdsClick_${suffix}(offer).then(confirmed => {
                if (!confirmed) console.error('NostrAds confirmation unavailable');
            }).catch(() => console.error('NostrAds confirmation unavailable'));
        });
    }
    next();
});`;
    return `// Express. Requires Node.js 20+.
${nodeHandler}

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

export function setupClickConfirmation(view, lifecycle, delegates, loadSetup, existingEvent) {
    const toggle = view.querySelector('[data-field="click-confirmation"]');
    const status = view.querySelector('[data-field="click-confirmation-status"]');
    const details = view.querySelector('[data-field="confirmation-setup"]');
    const secretField = view.querySelector('[data-field="confirmation-secret"]');
    const secretLabel = view.querySelector('[data-field="confirmation-secret-label"]');
    const language = view.querySelector('[data-field="confirmation-language"]');
    const code = view.querySelector('[data-field="confirmation-code"]');
    const setupStatus = view.querySelector('[data-field="confirmation-setup-status"]');
    const copyCode = view.querySelector('[data-field="copy-confirmation-code"]');
    const copySecret = view.querySelector('[data-field="copy-confirmation-secret"]');
    const integration = view.querySelector('[data-field="confirmation-integration"]');
    const browserSetup = view.querySelector('[data-field="confirmation-browser"]');
    const browserCode = view.querySelector('[data-field="confirmation-browser-code"]');
    const browserCopy = view.querySelector('[data-field="copy-confirmation-browser"]');
    const browserNote = view.querySelector('[data-field="confirmation-browser-note"]');
    const serverSetup = view.querySelector('[data-field="confirmation-server"]');
    let secret;
    let pendingSecret;
    const readonly = Boolean(existingEvent);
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
        const link = live ? JSON.parse(published.content).link : null;
        browserCode.textContent = fromBrowser ? browserConfirmationSnippet(live ? published.id : null, link) : '';
        secretLabel.textContent = live ? secretName(published.id) : '';
        browserCopy.disabled = !live;
        browserNote.textContent = live
            ? 'Paste this script on your landing page and install the matching endpoint below.'
            : 'Publish this creative to get its own script and server setup.';
        serverSetup.hidden = !live;
        const ready = Boolean(secret && endpoint && live);
        code.textContent = ready
            ? confirmationSnippet(language.value, endpoint, published.id, link, integration.value)
            : '';
        secretField.value = ready ? secret : '';
        copySecret.disabled = !ready;
        copyCode.hidden = !ready;
    }
    function update() {
        const profile = delegates.getSelectedProfile();
        const endpoint = confirmationEndpoint(profile);
        toggle.disabled = readonly || Boolean(published) || (!endpoint && !toggle.checked);
        status.dataset.state = endpoint ? 'available' : 'unavailable';
        if (endpoint) {
            status.textContent = 'Pay for a click after your website confirms the visit. Server setup is required.';
        } else if (delegates.isChecking()) {
            status.dataset.state = 'loading';
            status.textContent = 'Checking the delegate’s website confirmation settings…';
        } else if (toggle.checked && !readonly) {
            status.textContent = 'Choose a delegate with website confirmation or clear this checkbox before publishing.';
        } else if (profile) {
            status.textContent = 'Website confirmation is unavailable with this delegate. Select a delegate that offers it.';
        } else {
            status.textContent = 'Could not verify website confirmation. Check the delegate key or refresh its profile.';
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
    view.querySelector('[data-field="load-confirmation-setup"]').addEventListener('click', async () => {
        const target = published;
        try {
            if (!published) throw new Error('Publish the creative first.');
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
    function validate() {
        if (!toggle.checked) return null;
        const endpoint = confirmationEndpoint(delegates.getSelectedProfile());
        if (!endpoint) throw new Error('Choose a delegate that supports website click confirmation, or turn it off.');
        return endpoint;
    }
    update();
    return {
        validate,
        beforePublish() {
            if (!toggle.checked) { pendingSecret = null; return null; }
            publishingEndpoint = validate();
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
            setupStatus.textContent = 'Creative published. Complete its website setup below to enable payments.';
            toggle.disabled = true;
            return true;
        }
    };
}
