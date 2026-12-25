import { openPreview } from './edit/preview.js?v=e6f98528c824e2fcb6ac43a161f5a6e5141af357';
import { fetchImage, safeLinkUrl } from './ad-render.js?v=e6f98528c824e2fcb6ac43a161f5a6e5141af357';
import showSettingsDialog, {
    getConfig,
    getRelays,
    getBlossomEndpoints,
    getImageOrigins,
    previewImageUrl,
} from './components/options.js?v=e6f98528c824e2fcb6ac43a161f5a6e5141af357';
import showLogin from './components/login.js?v=e6f98528c824e2fcb6ac43a161f5a6e5141af357';
import { getAds } from './components/adstore.js?v=e6f98528c824e2fcb6ac43a161f5a6e5141af357';
import { campaignStatus, groupCampaigns, openCreative } from './components/campaigns.js?v=e6f98528c824e2fcb6ac43a161f5a6e5141af357';
import { loadCampaigns, openCampaign, pauseCreatives, invalidateCampaigns } from './components/private-campaigns.js?v=e6f98528c824e2fcb6ac43a161f5a6e5141af357';
import connectQr from './components/connect-qr.js?v=e6f98528c824e2fcb6ac43a161f5a6e5141af357';
import {loadDelegateDirectory} from './components/delegates.js?v=e6f98528c824e2fcb6ac43a161f5a6e5141af357';
import { login, logout, cancelLogin, getSession, createClient, restoreSession } from './components/session.js?v=e6f98528c824e2fcb6ac43a161f5a6e5141af357';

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

// Streaming updates can redraw the same thumbnail while its download is in flight.
const pendingThumbnails = new Map();
function downloadThumbnail(url) {
    if (!pendingThumbnails.has(url)) {
        pendingThumbnails.set(url, fetchImage(url).finally(() => pendingThumbnails.delete(url)));
    }
    return pendingThumbnails.get(url);
}

function thumbnail(item, origins) {
    const preview = document.createElement('span');
    preview.className = 'campaign-thumb';
    const url = item.format === 'image' && item.content.payload ? previewImageUrl(item.content.payload, origins) : null;
    if (url) {
        const image = document.createElement('img');
        image.alt = '';
        preview.append(image);
        const unavailable = () => { preview.textContent = 'Image unavailable'; };
        downloadThumbnail(url).then(blob => {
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
        preview.textContent = item.format === 'text' ? 'Aa' : item.stored?.data.file ? 'Private' : 'Image unavailable';
    }
    return preview;
}

function listingRow(items, title, caption, origins, expandable = false) {
    const row = document.createElement(expandable ? 'button' : 'div');
    if (expandable) row.type = 'button';
    row.className = 'campaign-row';
    const creative = textCell('', 'campaign-creative');
    const description = textCell('', 'campaign-description');
    description.append(textCell(title, 'campaign-name'), textCell(caption, 'muted'));
    creative.append(thumbnail(items[0], origins), description);
    const status = campaignStatus(items);
    const state = textCell({ upgrade: 'Republish', published: 'Active', expired: 'Ended', local: 'Saved', paused:'Paused', draft:'Draft' }[status], `status-pill ${status}`);
    const amount = Number(items[0].content.bid) / 1000;
    const varied = items.some((item) => item.content.bid !== items[0].content.bid);
    const price = Number.isFinite(amount) ? `${amount} ${amount === 1 ? 'sat' : 'sats'}` : '—';
    const bid = textCell(varied ? 'Varies' : price, 'bid-cell');
    bid.append(textCell('per interaction', 'muted'));
    const expiry = items[0].expiry;
    const date = expiry
        ? new Date(expiry * 1000).toLocaleDateString(undefined, { day: 'numeric', month: 'short', year: 'numeric' })
        : 'No end date';
    const end = textCell(items.some((item) => item.expiry !== expiry) ? 'Varies' : date, 'expiry-cell');
    row.append(creative, state, bid, end);
    return row;
}

const actionPaths = {
    code: 'M8 6l-6 6 6 6M16 6l6 6-6 6M14 4l-4 16',
    edit: 'M15 5l4 4M4 20l4.8-1 12-12a2.8 2.8 0 0 0-4-4l-12 12L4 20Z',
    pause: 'M6 4h3.5v16H6zM14.5 4H18v16h-3.5z',
    play: 'M6 4.5a1 1 0 0 1 1.5-.86l13 7.5a1 1 0 0 1 0 1.72l-13 7.5A1 1 0 0 1 6 19.5Z',
    preview: 'M2 12s3.5-7 10-7 10 7 10 7-3.5 7-10 7S2 12 2 12ZM15 12a3 3 0 1 1-6 0 3 3 0 0 1 6 0Z'
};

function actionButton(icon, label, onClick) {
    const button = document.createElement('button');
    button.type = 'button';
    button.title = label;
    button.setAttribute('aria-label', label);
    button.dataset.action = icon;
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    svg.setAttribute('aria-hidden', 'true');
    svg.setAttribute('viewBox', '0 0 24 24');
    const path = document.createElementNS(svg.namespaceURI, 'path');
    path.setAttribute('d', actionPaths[icon]);
    svg.append(path);
    button.append(svg);
    button.addEventListener('click', onClick);
    return button;
}

function withActions(row, group, items, actions, parent) {
    const wrap = document.createElement('div');
    wrap.className = 'campaign-line';
    const tools = document.createElement('div');
    tools.className = 'campaign-tools';
    tools.setAttribute('role','group');
    tools.setAttribute('aria-label',parent ? group.name : items[0].title);
    const running = items.filter(item => item.status === 'published');
    const paused = items.filter(item => item.status === 'paused');
    const drafts = items.filter(item => item.status === 'draft');
    const subject = parent ? 'campaign' : 'creative';
    if (items.length === 1) {
        tools.append(actionButton('preview','Preview creative',() => actions.preview(items[0])));
    }
    if (parent) tools.append(actionButton('edit','Edit campaign',() => openCampaign(group, false, '', !actions.ready())));
    if (parent && items.some(item => item.content.interaction_confirmation)) {
        tools.append(actionButton('code','Show campaign HTML',() => openCampaign(group, false, 'tracking')));
    }
    if (running.length) {
        tools.append(actionButton('pause','Pause ' + subject,() => actions.pause(running)));
    }
    // A group-level resume must never publish an unstarted draft.
    const selection = paused.length ? paused : drafts;
    if (selection.length) {
        const label = items.length > 1
            ? (paused.length ? 'Resume paused creatives' : 'Start drafts')
            : (paused.length ? 'Resume ' : 'Start ') + subject;
        tools.append(actionButton('play', label, () => {
            if (!paused.length && !confirm(`Start ${selection.length} saved creative(s) in this campaign?`)) return;
            openCampaign(group,selection,parent ? '' : selection[0].stored.key);
        }));
    }
    if (!actions.ready()) {
        for (const button of tools.querySelectorAll('button:not([data-action="preview"]):not([data-action="edit"])')) button.disabled = true;
    }
    wrap.append(row,tools);
    return wrap;
}

function creativeRow(item, origins, group, actions, parent = false) {
    const title = parent ? group.name : item.title;
    const caption = `${item.format === 'image' ? 'Image' : 'Text'} · ${item.size}`;
    const row = listingRow([item], title, caption, origins);
    return withActions(row,group,[item],actions,parent);
}

function campaignRow(group, visible, origins, expanded, actions) {
    const total = group.creatives.length;
    if (total === 1) return creativeRow(visible[0], origins, group, actions, true);
    const container = document.createElement('div');
    container.className = 'campaign-group';
    const caption = visible.length === total ? `${total} creatives` : `${visible.length} of ${total} creatives`;
    const summary = listingRow(visible, group.name, caption, origins, true);
    summary.classList.add('campaign-toggle');
    const children = document.createElement('div');
    children.className = 'campaign-variants';
    children.id = `creatives-${group.id}`;
    summary.setAttribute('aria-controls', children.id);
    const show = (open) => {
        summary.setAttribute('aria-expanded', String(open));
        children.hidden = !open;
        if (!open || children.childElementCount) return;
        for (const item of visible) children.append(creativeRow(item, origins, group, actions));
        const add = document.createElement('button');
        add.type = 'button';
        add.className = 'secondary add-creative';
        add.disabled = !actions.ready();
        add.textContent = '＋ Add creative';
        add.addEventListener('click', () => visible[0].event && !visible[0].stored ? openCreative(visible[0].event, 'add') : openCampaign(group));
        children.append(add);
    };
    summary.addEventListener('click', () => {
        if (children.hidden) expanded.add(group.id);
        else expanded.delete(group.id);
        show(children.hidden);
    });
    show(expanded.has(group.id) || visible.length < total);
    container.append(withActions(summary,group,group.creatives,actions,true), children);
    return container;
}

async function dashboard(epoch) {
    document.title = 'Campaigns · NostrAds';
    workspace.innerHTML = `
        <div class="page-heading"><div><p class="eyebrow">Campaign manager</p><h1>Campaigns</h1><p class="muted">Manage your ads, placements and budgets.</p></div><a class="button" id="createNew" href="#new">＋ New campaign</a></div>
        <div class="metrics"><div><span>Active</span><strong id="published-count">—</strong><small>Running campaigns</small></div><div><span>Expired</span><strong id="expired-count">—</strong><small>Past their end date</small></div><div><span>Paused &amp; drafts</span><strong id="saved-count">—</strong><small>Saved privately</small></div></div>
        <div class="campaign-panel"><div class="panel-toolbar"><h2>All campaigns <span class="count" id="campaign-count">0</span></h2><button type="button" class="secondary" id="refresh">↻ Refresh</button></div>
        <div class="filters"><label class="search-label"><span class="sr-only">Search campaigns</span><input id="campaign-search" type="search" placeholder="Search campaigns…"></label><select id="status-filter" aria-label="Campaign status"><option value="all">All statuses</option><option value="published">Published</option><option value="upgrade">Needs republication</option><option value="paused">Paused</option><option value="draft">Drafts</option><option value="expired">Expired</option><option value="local">Saved locally</option></select><select id="format-filter" aria-label="Creative format"><option value="all">All formats</option><option value="image">Image</option><option value="text">Text</option></select></div>
        <p id="console-status" role="status"></p><div id="campaign-list"></div></div>
        `;
    document.querySelector('#refresh').addEventListener('click', () => { invalidateCampaigns(); renderRoute(); });
    const list = document.querySelector('#campaign-list');
    const status = document.querySelector('#console-status');
    const refresh = document.querySelector('#refresh');
    const expanded = new Set();
    let client;
    let closePreview;
    disposeView = () => {
        closePreview?.();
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
    const account = getSession();
    const current = () => epoch === generation && getSession() === account;
    let groups = [];
    let origins = [];
    let ready = false;
    async function pause(items) {
        if (!current() || !ready || list.inert) return;
        if (items.some(item => item.edited)) {
            status.textContent = 'Publish or discard your pending edits before pausing this campaign.';
            return;
        }
        if (!confirm(`Pause ${items.length} active creative(s)? An encrypted copy will be saved before withdrawal.`)) return;
        list.inert = true;
        refresh.disabled = true;
        status.textContent = 'Saving an encrypted copy and pausing ads…';
        try {
            const [relays,servers] = await Promise.all([getRelays(),getBlossomEndpoints()]);
            if (!current()) return;
            client = createClient(relays,servers);
            await pauseCreatives(client,items,() => { if (!current()) throw new Error('Account changed.'); });
            if (current()) renderRoute();
        } catch (error) {
            if (current()) status.textContent = 'Pause incomplete. Refresh before retrying. ' + error.message;
        } finally {
            client?.close();
            client = null;
            if (current()) { list.inert = false; refresh.disabled = false; }
        }
    }
    const actions = {
        ready: () => ready,
        pause,
        preview(item) {
            if (!current()) return;
            closePreview?.();
            closePreview = openPreview(item, origins);
        }
    };
    function draw() {
        if (!current()) return;
        const count = status => groups.filter(group => campaignStatus(group.creatives) === status).length;
        document.querySelector('#published-count').textContent = count('published');
        document.querySelector('#expired-count').textContent = count('expired');
        document.querySelector('#saved-count').textContent = count('paused') + count('draft');
        document.querySelector('#campaign-count').textContent = groups.length;
        const query = document.querySelector('#campaign-search').value.toLowerCase().trim();
        const selectedStatus = document.querySelector('#status-filter').value;
        const selectedFormat = document.querySelector('#format-filter').value;
        list.replaceChildren();
        const heading = document.createElement('div');
        heading.className = 'campaign-columns';
        for (const title of ['Campaign', 'Status', 'Bid / interaction', 'End date', '']) heading.append(textCell(title));
        list.append(heading);
        for (const group of groups) {
            const matchesGroup = `${group.name} ${group.id}`.toLowerCase().includes(query);
            const visible = group.creatives.filter(item =>
                (selectedStatus === 'all' || item.status === selectedStatus) &&
                (selectedFormat === 'all' || item.format === selectedFormat) &&
                (matchesGroup || `${item.title} ${item.event?.id || ''}`.toLowerCase().includes(query))
            );
            if (visible.length) list.append(campaignRow(group,visible,origins,expanded,actions));
        }
        if (list.childElementCount === 1 && ready) empty(groups.length ? 'No matching campaigns' : 'No campaigns yet',
            groups.length ? 'Try another search or filter.' : 'Create a campaign to publish your first ad.');
    }
    for (const id of ['campaign-search','status-filter','format-filter']) document.querySelector('#'+id).oninput = draw;
    try {
        const pending = loadCampaigns({onPublic: snapshot => {
            if (!current() || !origins.length) return;
            groups = snapshot;
            status.textContent = 'Checking remaining relays and saved drafts…';
            draw();
        }});
        const [saved,allowed] = await Promise.all([getAds(),getImageOrigins()]);
        if (!current()) return;
        origins = allowed;
        if (saved.length) {
            groups = groupCampaigns(account.pubkey,saved,[]);
            draw();
        }
        const snapshot = await pending;
        if (!current()) return;
        groups = snapshot.groups;
        ready = true;
        draw();
        status.textContent = snapshot.failed ? 'Some campaigns or withdrawals could not be refreshed. Check your relays before restarting ads.'
            : snapshot.privateFailed ? 'Some private drafts could not be opened. Check your signer and relays.'
            : `Last updated at ${new Date().toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}`;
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
                import('./edit/edit.js?v=e6f98528c824e2fcb6ac43a161f5a6e5141af357'),
                fetch(new URL('./edit/form.html?v=e6f98528c824e2fcb6ac43a161f5a6e5141af357', import.meta.url)),
            ]);
            const html = new DOMParser().parseFromString(await response.text(), 'text/html');
            if (epoch !== generation || getSession() !== account) return;
            const params = new URLSearchParams(route.includes('?') ? route.slice(route.indexOf('?') + 1) : '');
            const heading = route === 'new' ? 'New campaign' : params.has('campaign') ? 'Edit campaign' : params.has('add') ? 'Add creative'
                : params.has('duplicate') ? 'Duplicate creative' : 'Creative details';
            const help = params.has('campaign') ? 'Edit individual creatives or manage the whole campaign.' : route === 'new'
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
