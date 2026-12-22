import {safeLinkUrl} from '../ad-render.js';

export function confirmationEndpoint(profile) {
    const capability = profile?.['nostrads:click_confirmation'];
    if (capability?.version !== 1 || !safeLinkUrl(capability.url)) return null;
    const url = new URL(capability.url);
    return url.pathname === '/v1/confirm' && !url.search && !url.hash ? url.href : null;
}

export function confirmationSnippet(language, endpoint, bidId, landingPage) {
    if (!/^[0-9a-f]{64}$/.test(bidId) || !confirmationEndpoint({
        'nostrads:click_confirmation': {version: 1, url: endpoint}
    })) throw new Error('Invalid campaign setup');
    const path = new URL(landingPage).pathname;
    const phpQuote = value => "'" + value.replaceAll('\\', '\\\\').replaceAll("'", "\\'") + "'";
    if (language === 'php') return `<?php
// Run on your landing page after accepting the request. Requires PHP cURL.
$offer = $_GET['nostrads_offer'] ?? '';
if (($_SERVER['REQUEST_METHOD'] ?? '') === 'GET' && is_string($offer) && preg_match('/^[0-9a-f]{64}$/D', $offer)) {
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
        if ($status === 200 || ($status >= 400 && $status < 500 && $status !== 404)) break;
        if ($attempt < 2) sleep(1);
    }
}
?>`;
    if (language === 'python') return `# Flask: register after creating app. Install requests.
import hashlib, hmac, os, re, time
import requests
from flask import request

@app.after_request
def confirm_nostrads_click(response):
    offer = request.args.get('nostrads_offer', '')
    if request.method != 'GET' or request.path != ${JSON.stringify(path)} or response.status_code >= 400 or not re.fullmatch(r'[0-9a-f]{64}', offer):
        return response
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
            if result.status_code == 200 or (400 <= result.status_code < 500 and result.status_code != 404):
                break
        except requests.RequestException:
            pass
        if attempt < 2:
            time.sleep(1)
    return response`;
    if (language !== 'node') throw new Error('Unknown server language');
    return `// Express: register before your landing-page route. Requires Node.js 20+.
const {createHmac} = require('node:crypto');
app.use((req, res, next) => {
    const offer = req.query.nostrads_offer;
    if (req.method === 'GET' && req.path === ${JSON.stringify(path)} && typeof offer === 'string' && /^[0-9a-f]{64}$/.test(offer)) {
        res.once('finish', () => {
            if (res.statusCode < 400) confirmNostrAdsClick(offer).catch(() => console.error('NostrAds confirmation unavailable'));
        });
    }
    next();
});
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
            if (result.ok || (result.status >= 400 && result.status < 500 && result.status !== 404)) return;
        } catch (_) {}
        if (attempt < 2) await new Promise(resolve => setTimeout(resolve, 1000));
    }
    throw new Error('NostrAds confirmation unavailable');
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
    let secret;
    let pendingSecret;
    let published = existingEvent;
    let publishingEndpoint;
    let setupEndpoint;
    const readonly = Boolean(view.querySelector('#submit')?.hidden || view.querySelector('#submit')?.style.display === 'none');
    const publishedEndpoint = () => confirmationEndpoint(delegates.getProfile(
        published?.tags?.find(tag => tag[0] === 'D')?.[1] || '')) || setupEndpoint;
    function renderCode() {
        const endpoint = published && publishedEndpoint();
        if (!secret || !endpoint) return;
        code.textContent = confirmationSnippet(language.value, endpoint, published.id, JSON.parse(published.content).link);
        secretField.value = secret;
        copyCode.hidden = false;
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
        details.hidden = !(published && JSON.parse(published.content).click_confirmation);
        renderCode();
    }
    view.addEventListener('nostrads:delegate-selection', update);
    lifecycle.cleanup.push(() => {
        view.removeEventListener('nostrads:delegate-selection', update);
        secret = null;
        pendingSecret = null;
        secretField.value = '';
        code.textContent = '';
    });
    toggle.addEventListener('change', update);
    language.disabled = false;
    language.addEventListener('change', renderCode);
    view.querySelector('#load-confirmation-setup').addEventListener('click', async () => {
        const target = published;
        try {
            if (!published) throw new Error('Publish the campaign first.');
            if (secret) { renderCode(); return; }
            const result = await loadSetup(target);
            if (!lifecycle.active || published?.id !== target?.id) return;
            secret = result.secret;
            renderCode();
            if (!publishedEndpoint()) throw new Error('The delegate has not published its confirmation endpoint.');
            setupStatus.textContent = '';
        } catch (error) { setupStatus.textContent = error.message; }
    });
    view.querySelector('#copy-confirmation-secret').addEventListener('click', async () => {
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
            setupStatus.textContent = 'Campaign published. Add this code and secret to your website’s server to enable payments.';
            details.scrollIntoView({behavior: 'smooth', block: 'start'});
            return true;
        }
    };
}
