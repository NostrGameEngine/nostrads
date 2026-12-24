import { fetchImage, safeLinkUrl } from './ad-render.js';
import showSettingsDialog, {
    getConfig,
    getRelays,
    getBlossomEndpoints,
    getImageOrigins,
    previewImageUrl,
} from './components/options.js';
import showLogin from './components/login.js';
import { getAds } from './components/adstore.js';
import { campaignStatus, groupCampaigns, openCreative } from './components/campaigns.js';
import connectQr from './components/connect-qr.js';
import {loadDelegateDirectory} from './components/delegates.js?v=7';
import { login, logout, cancelLogin, getSession, createClient, restoreSession } from './components/session.js';

const workspace = document.querySelector('#workspace');
const dialog = document.querySelector('#auth-dialog');
const qr = connectQr(document.body);
let method = 'extension';
let authAttempt = 0;
let generation = 0;
let disposeView = () => {};
let restoringApproval = false;

function openLogin() {
    document.querySelector('#auth-title').textContent = getSession() ? 'Switch Nostr account' : 'Log in to NostrAds';
    if (!dialog.open) dialog.showModal();
}
window.addEventListener('nostrads:login-request', openLogin);
window.addEventListener('nostrads:unlock-request', ({ detail }) => {
    openLogin();
    dialog.querySelector('[data-method="ncryptsec"]').click();
    document.querySelector('#encrypted-key').value = detail.encryptedKey;
    document.querySelector('#auth-status').textContent = 'Enter your password to unlock your account.';
    document.querySelector('#key-password').focus();
});
document.querySelector('#login').addEventListener('click', () => {
    if (!getSession()) openLogin();
    else {
        document.querySelector('#auth-title').textContent = 'Switch Nostr account';
        openLogin();
    }
});
document.querySelector('#logout').addEventListener('click', logout);
document.querySelector('#auth-close').addEventListener('click', () => {
    clearLogin();
    dialog.close();
});
dialog.addEventListener('close', clearLogin);
dialog.addEventListener('cancel', clearLogin);
function clearLogin() {
    restoringApproval = false;
    authAttempt++;
    cancelLogin();
    qr.clear();
    document.querySelector('#connect-invitation').hidden = true;
    dialog.querySelectorAll('input, textarea').forEach((input) => {
        input.value = '';
    });
    document.querySelector('#auth-notice').hidden = true;
    document.querySelector('#auth-approval').hidden = true;
    document.querySelector('#auth-approval').removeAttribute('href');
    document.querySelector('#auth-status').textContent = '';
    setBusy(false);
}
function setBusy(busy) {
    document.querySelector('#auth-submit').disabled = busy;
    document.querySelector('#generate-connect').disabled = busy;
    dialog.querySelectorAll('[data-method]').forEach((button) => {
        button.disabled = busy;
    });
}
function signerNotice(type, url) {
    const status = document.querySelector('#auth-status');
    document.querySelector('#auth-notice').hidden = false;
    if (type === 'nostrconnect') {
        document.querySelector('#connect-invitation').hidden = false;
        document.querySelector('#connect-link').value = url;
        qr.show(url);
    }
    if (type === 'auth_url') {
        const safe = safeLinkUrl(url);
        if (!safe) {
            status.textContent = 'The signer returned an unsupported approval link.';
            return;
        }
        const link = document.querySelector('#auth-approval');
        link.href = safe;
        link.hidden = false;
        status.textContent = 'Open the approval link to continue in your signer.';
    }
}
window.addEventListener('nostrads:signer-notice', ({ detail }) => {
    restoringApproval = true;
    openLogin();
    setBusy(true);
    signerNotice(detail.type, detail.url);
});
window.addEventListener('nostrads:restore-error', () => {
    if (!restoringApproval) return;
    restoringApproval = false;
    setBusy(false);
    document.querySelector('#auth-status').textContent = 'Could not reconnect to your signer. Log in again.';
});
for (const button of dialog.querySelectorAll('[data-method]')) {
    button.addEventListener('click', () => {
        method = button.dataset.method;
        qr.clear();
        document.querySelector('#connect-invitation').hidden = true;
        dialog
            .querySelectorAll('[data-method]')
            .forEach((item) => item.setAttribute('aria-pressed', String(item === button)));
        dialog.querySelectorAll('[data-auth]').forEach((item) => {
            item.hidden = item.dataset.auth !== method;
        });
        dialog.querySelectorAll('input, textarea').forEach((input) => {
            input.value = '';
        });
        document.querySelector('#auth-notice').hidden = true;
        document.querySelector('#auth-status').textContent = '';
        document.querySelector('#auth-submit').textContent = {
            extension: 'Log in with extension',
            bunker: 'Connect remote signer',
            nsec: 'Log in with private key',
            ncryptsec: 'Unlock and log in',
        }[method];
    });
}
async function authenticate(selectedMethod) {
    const attempt = ++authAttempt;
    const status = document.querySelector('#auth-status');
    const value = {
        extension: '',
        bunker: document.querySelector('#bunker-url').value.trim(),
        nsec: document.querySelector('#nsec-key').value.trim(),
        ncryptsec: document.querySelector('#encrypted-key').value.trim(),
        connect: '',
    }[selectedMethod];
    const password = document.querySelector('#key-password').value;
    if (selectedMethod === 'extension' && !window.nostr) {
        status.textContent = 'No NIP-07 extension was found. Enable your extension or choose another login method.';
        return;
    }
    const isHexKey = selectedMethod === 'nsec' && /^[0-9a-f]{64}$/i.test(value);
    if (['nsec', 'ncryptsec'].includes(selectedMethod) && !isHexKey && !value.startsWith(selectedMethod + '1')) {
        status.textContent = `Enter a valid ${selectedMethod} key.`;
        return;
    }
    if (selectedMethod === 'bunker' && !value.startsWith('bunker://')) {
        status.textContent = 'Paste a bunker:// link, or generate a nostrconnect link.';
        return;
    }
    qr.clear();
    document.querySelector('#connect-invitation').hidden = true;
    setBusy(true);
    status.textContent = selectedMethod === 'ncryptsec' ? 'Unlocking your key…' : 'Connecting…';
    try {
        // Let the pending state paint before key derivation begins.
        await new Promise((resolve) => setTimeout(resolve, 30));
        if (!dialog.open || attempt !== authAttempt) return;
        await login(selectedMethod, value, password, await getRelays(), signerNotice);
        dialog.close();
    } catch (error) {
        if (attempt === authAttempt && error.name !== 'AbortError') {
            qr.clear();
            document.querySelector('#connect-invitation').hidden = true;
            document.querySelector('#connect-link').value = '';
            status.textContent = error.message;
        }
    } finally {
        if (attempt !== authAttempt) return;
        dialog.querySelectorAll('input').forEach((input) => {
            input.value = '';
        });
        document.querySelector('#encrypted-key').value = '';
        setBusy(false);
    }
}
document.querySelector('#auth-form').addEventListener('submit', (event) => {
    event.preventDefault();
    authenticate(method);
});
document.querySelector('#generate-connect').addEventListener('click', () => authenticate('connect'));
document.querySelector('#copy-connect').addEventListener('click', async () => {
    const input = document.querySelector('#connect-link');
    try {
        await navigator.clipboard.writeText(input.value);
    } catch (_) {
        input.focus();
        input.select();
        document.execCommand('copy');
    }
});

document.querySelector('#settings').addEventListener('click', () => showSettingsDialog(document.body));
async function updateAccount() {
    showLogin(document.body);
    document.querySelector('#logout').hidden = !getSession();
    const relays = await getRelays();
    document.querySelector('#network-summary').textContent = `${relays.length} configured relays`;
    const isDemo = (await getConfig()).testmode;
    document.body.classList.toggle('console-demo', isDemo);
    document.querySelector('#demo-badge').hidden = !isDemo;
    document.querySelector('#demo-banner').hidden = !isDemo;
}
window.addEventListener('nostrads:session', () => {
    updateAccount();
    if (restoringApproval && getSession()) dialog.close();
    renderRoute();
});
window.addEventListener('nostrads:network', () => {
    updateAccount();
    renderRoute();
});
window.addEventListener('hashchange', renderRoute);

function textCell(value, className) {
    const element = document.createElement('span');
    element.textContent = value;
    if (className) element.className = className;
    return element;
}

function thumbnail(item, origins) {
    const preview = document.createElement('span');
    preview.className = 'campaign-thumb';
    const url = item.format === 'image' ? previewImageUrl(item.content.payload, origins) : null;
    if (url) {
        const image = document.createElement('img');
        image.alt = '';
        preview.append(image);
        const unavailable = () => { preview.textContent = 'Image unavailable'; };
        fetchImage(url).then(blob => {
            if (!preview.isConnected) return;
            const source = URL.createObjectURL(blob);
            image.onload = () => URL.revokeObjectURL(source);
            image.onerror = () => {
                URL.revokeObjectURL(source);
                unavailable();
            };
            image.src = source;
        }).catch(unavailable);
    } else {
        preview.textContent = item.format === 'text' ? 'Aa' : 'Image unavailable';
    }
    return preview;
}

function listingRow(items, title, caption, origins, arrow) {
    const row = document.createElement('button');
    row.type = 'button';
    row.className = 'campaign-row';
    const creative = textCell('', 'campaign-creative');
    const description = textCell('', 'campaign-description');
    description.append(textCell(title, 'campaign-name'), textCell(caption, 'muted'));
    creative.append(thumbnail(items[0], origins), description);
    const status = campaignStatus(items);
    const state = textCell({ published: 'Active', expired: 'Ended', local: 'Saved' }[status], `status-pill ${status}`);
    const amount = Number(items[0].content.bid) / 1000;
    const varied = items.some((item) => item.content.bid !== items[0].content.bid);
    const price = Number.isFinite(amount) ? `${amount} ${amount === 1 ? 'sat' : 'sats'}` : '—';
    const bid = textCell(varied ? 'Varies' : price, 'bid-cell');
    bid.append(textCell('per click', 'muted'));
    const expiry = items[0].expiry;
    const date = expiry
        ? new Date(expiry * 1000).toLocaleDateString(undefined, { day: 'numeric', month: 'short', year: 'numeric' })
        : 'No end date';
    const end = textCell(items.some((item) => item.expiry !== expiry) ? 'Varies' : date, 'expiry-cell');
    row.append(creative, state, bid, end, textCell(arrow, 'row-arrow'));
    return row;
}

function creativeRow(item, origins, title = item.title) {
    const caption = `${item.format === 'image' ? 'Image' : 'Text'} · ${item.size}`;
    const row = listingRow([item], title, caption, origins, '↗');
    row.setAttribute('aria-label', `Open ${title}`);
    row.addEventListener('click', () => openCreative(item.event, 'see', item.live));
    return row;
}

function campaignRow(group, visible, origins, expanded) {
    const total = group.creatives.length;
    if (total === 1) return creativeRow(visible[0], origins, group.name);
    const container = document.createElement('div');
    container.className = 'campaign-group';
    const caption = visible.length === total ? `${total} creatives` : `${visible.length} of ${total} creatives`;
    const summary = listingRow(visible, group.name, caption, origins, '⌄');
    summary.classList.add('campaign-toggle');
    const children = document.createElement('div');
    children.className = 'campaign-variants';
    children.id = `creatives-${group.id}`;
    summary.setAttribute('aria-controls', children.id);
    const show = (open) => {
        summary.setAttribute('aria-expanded', String(open));
        children.hidden = !open;
        if (!open || children.childElementCount) return;
        for (const item of visible) children.append(creativeRow(item, origins));
        const add = document.createElement('button');
        add.type = 'button';
        add.className = 'secondary add-creative';
        add.textContent = '＋ Add creative';
        add.addEventListener('click', () => openCreative(visible[0].event, 'add'));
        children.append(add);
    };
    summary.addEventListener('click', () => {
        if (children.hidden) expanded.add(group.id);
        else expanded.delete(group.id);
        show(children.hidden);
    });
    show(expanded.has(group.id) || visible.length < total);
    container.append(summary, children);
    return container;
}

async function dashboard(epoch) {
    document.title = 'Campaigns · NostrAds';
    workspace.innerHTML = `
        <div class="page-heading"><div><p class="eyebrow">Campaign manager</p><h1>Campaigns</h1><p class="muted">Manage your ads, placements and budgets.</p></div><a class="button" id="createNew" href="#new">＋ New campaign</a></div>
        <div class="metrics"><div><span>Active</span><strong id="published-count">—</strong><small>Running campaigns</small></div><div><span>Expired</span><strong id="expired-count">—</strong><small>Past their end date</small></div><div><span>Saved on this device</span><strong id="local-count">—</strong><small>Saved copies</small></div></div>
        <div class="campaign-panel"><div class="panel-toolbar"><h2>All campaigns <span class="count" id="campaign-count">0</span></h2><button type="button" class="secondary" id="refresh">↻ Refresh</button></div>
        <div class="filters"><label class="search-label"><span class="sr-only">Search campaigns</span><input id="campaign-search" type="search" placeholder="Search campaigns…"></label><select id="status-filter" aria-label="Campaign status"><option value="all">All statuses</option><option value="published">Published</option><option value="expired">Expired</option><option value="local">Saved locally</option></select><select id="format-filter" aria-label="Creative format"><option value="all">All formats</option><option value="image">Image</option><option value="text">Text</option></select></div>
        <p id="console-status" role="status"></p><div id="campaign-list"></div></div>
        `;
    document.querySelector('#refresh').addEventListener('click', renderRoute);
    const list = document.querySelector('#campaign-list');
    const status = document.querySelector('#console-status');
    const refresh = document.querySelector('#refresh');
    const expanded = new Set();
    let client;
    disposeView = () => {
        client?.close();
    };
    function empty(title, description, loginAction = false) {
        list.replaceChildren();
        const box = document.createElement('div');
        box.className = 'empty-state';
        box.append(textCell('▦', 'empty-icon'), textCell(title, 'empty-title'), textCell(description, 'muted'));
        if (loginAction) {
            const button = document.createElement('button');
            button.type = 'button';
            button.textContent = 'Log in';
            button.addEventListener('click', openLogin);
            box.append(button);
        }
        list.append(box);
    }
    if (!getSession()) {
        status.textContent = 'Log in to see your campaigns.';
        refresh.disabled = true;
        empty('Manage your campaigns', 'Log in to create and manage your campaigns.', true);
        return;
    }
    status.textContent = 'Loading your campaigns…';
    refresh.disabled = true;
    try {
        const saved = await getAds();
        if (epoch !== generation) return;
        client = createClient(await getRelays(), await getBlossomEndpoints());
        let live = [];
        let failed = false;
        try {
            live = await client.list();
        } catch (_) {
            failed = true;
        }
        if (epoch !== generation) return;
        const groups = groupCampaigns(getSession().pubkey, saved, live);
        const count = (status) => groups.filter((group) => campaignStatus(group.creatives) === status).length;
        document.querySelector('#published-count').textContent = count('published');
        document.querySelector('#expired-count').textContent = count('expired');
        document.querySelector('#local-count').textContent = groups.filter((group) =>
            group.creatives.some((item) => !item.live)
        ).length;
        document.querySelector('#campaign-count').textContent = groups.length;
        status.textContent = failed
            ? 'Could not refresh your campaigns. Showing saved copies. Check your connection and try again.'
            : `Last updated at ${new Date().toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}`;
        const origins = await getImageOrigins();
        if (epoch !== generation) return;
        function draw() {
            const query = document.querySelector('#campaign-search').value.toLowerCase().trim();
            const selectedStatus = document.querySelector('#status-filter').value;
            const selectedFormat = document.querySelector('#format-filter').value;
            list.replaceChildren();
            const heading = document.createElement('div');
            heading.className = 'campaign-columns';
            for (const title of ['Campaign', 'Status', 'Bid / click', 'End date', '']) heading.append(textCell(title));
            list.append(heading);
            for (const group of groups) {
                const matchesGroup = `${group.name} ${group.id}`.toLowerCase().includes(query);
                const visible = group.creatives.filter(
                    (item) =>
                        (selectedStatus === 'all' || item.status === selectedStatus) &&
                        (selectedFormat === 'all' || item.format === selectedFormat) &&
                        (matchesGroup || `${item.title} ${item.event.id}`.toLowerCase().includes(query))
                );
                if (!visible.length) continue;
                list.append(campaignRow(group, visible, origins, expanded));
            }
            if (list.childElementCount === 1) {
                empty(
                    groups.length ? 'No matching campaigns' : 'No campaigns yet',
                    groups.length ? 'Try another search or filter.' : 'Create a campaign to publish your first ad.'
                );
            }
        }
        for (const id of ['campaign-search', 'status-filter', 'format-filter'])
            document.querySelector(`#${id}`).addEventListener('input', draw);
        draw();
    } catch (_) {
        if (epoch === generation)
            status.textContent = 'Could not load campaigns. Check your signer and network settings.';
    } finally {
        client?.close();
        client = null;
        if (epoch === generation) refresh.disabled = false;
    }
}

async function renderRoute() {
    const epoch = ++generation;
    disposeView();
    disposeView = () => {};
    const route = location.hash.slice(1);
    const editing = route === 'new' || route.startsWith('edit?');
    const account = getSession();
    document.querySelector('#campaigns-nav').classList.toggle('active', !editing);
    workspace.classList.toggle('editor-workspace', editing && Boolean(account));
    if (editing && !account) {
        document.title = 'Log in · NostrAds';
        workspace.innerHTML = `
            <div class="page-heading"><div><h1>Log in to manage campaigns</h1>
            <p class="muted">Connect your Nostr account to open the campaign editor.</p></div>
            <button type="button" id="editor-login">Log in</button></div>`;
        workspace.querySelector('#editor-login').addEventListener('click', openLogin);
        return;
    }
    if (editing) {
        workspace.innerHTML = '<p role="status">Loading campaign editor…</p>';
        try {
            const [{ mountEditor }, response] = await Promise.all([
                import('./edit/edit.js?v=7'),
                fetch(new URL('./edit/form.html?v=7', import.meta.url)),
            ]);
            const html = new DOMParser().parseFromString(await response.text(), 'text/html');
            if (epoch !== generation || getSession() !== account) return;
            const params = new URLSearchParams(route.includes('?') ? route.slice(route.indexOf('?') + 1) : '');
            const heading = route === 'new' ? 'New campaign' : params.has('add') ? 'Add creative'
                : params.has('duplicate') ? 'Duplicate creative' : 'Creative details';
            const help = route === 'new'
                ? 'Add one or more creatives. Each has its own budget and payment settings.'
                : params.has('duplicate')
                    ? 'Edit this copy and publish it alongside the original in the same campaign.'
                : params.has('add')
                    ? 'New creatives run alongside the others in this campaign.'
                    : 'Each creative has its own bid, budget and end date.';
            workspace.innerHTML = `<div class="page-heading"><div><p class="eyebrow">Campaign manager</p><h1>${heading}</h1><p class="muted">${help}</p></div><a class="secondary button" href="#campaigns">← All campaigns</a></div>`;
            const editor = document.createElement('div');
            editor.className = 'editor-view';
            editor.append(html.querySelector('#adForm'));
            workspace.append(editor);
            const dispose = mountEditor(editor, params);
            if (epoch !== generation) dispose();
            else disposeView = dispose;
        } catch (_) {
            if (epoch === generation) workspace.textContent = 'Could not load the editor. Refresh to try again.';
        }
    } else await dashboard(epoch);
}
document.querySelector('#login').disabled = false;
document.querySelector('#settings').disabled = false;
loadDelegateDirectory().catch(() => {});
updateAccount();
renderRoute();
restoreSession();
