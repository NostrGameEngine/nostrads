import NostrAds from '../nostr-ads.js?v=5534a488645d5c1f1e7c25c09fca48855aea7914';
import {getConfig, getRelays} from './options.js?v=5534a488645d5c1f1e7c25c09fca48855aea7914';
import {safeLinkUrl} from '../ad-render.js?v=5534a488645d5c1f1e7c25c09fca48855aea7914';
import {confirmationEndpoint} from './click-confirmation.js?v=5534a488645d5c1f1e7c25c09fca48855aea7914';

function publicProfile(profile, pubkey) {
    return {...profile, pubkey,
        name: typeof profile.name === 'string' ? profile.name : '',
        display_name: typeof profile.display_name === 'string' ? profile.display_name : '',
        about: typeof profile.about === 'string' ? profile.about : ''};
}

function decodeProfile(event) {
    try {
        const profile = JSON.parse(event.content);
        if (!profile || typeof profile !== 'object' || Array.isArray(profile)) return null;
        return publicProfile(profile, event.pubkey);
    } catch (_) {
        return null;
    }
}

let cachedDirectory;
let cachedRelays;
let directoryExpires = 0;
export async function loadDelegateDirectory() {
    const relays = await getRelays();
    const key = JSON.stringify(relays);
    if (!cachedDirectory || cachedRelays !== key || Date.now() >= directoryExpires) {
        cachedRelays = key;
        directoryExpires = Date.now() + 60000;
        const network = NostrAds.newConsoleNetwork();
        const request = network.discoverDelegates(relays).then(({profiles}) => profiles).finally(() => network.close());
        cachedDirectory = request;
        request.catch(() => { if (cachedDirectory === request) cachedDirectory = null; });
    }
    return cachedDirectory;
}
window.addEventListener('nostrads:network', () => { cachedDirectory = null; });

export async function lookupConfirmationEndpoint(key) {
    const relays = await getRelays();
    const network = NostrAds.newConsoleNetwork();
    try {
        const {profiles} = await network.lookupDelegate(relays, key);
        const event = profiles.find(event => event.pubkey === key);
        return event && confirmationEndpoint(decodeProfile(event));
    } finally {
        network.close();
    }
}

function feeDescription(profile) {
    if (typeof profile['nostrads:fees'] !== 'string') return 'Service fee not published';
    const parts = profile['nostrads:fees'].split(':');
    if (parts.length !== 3 || parts.some(value => !value.trim())) return 'Service fee not published';
    const [min, rate, max] = parts.map(Number);
    if (!Number.isSafeInteger(min) || !Number.isSafeInteger(max) || !Number.isFinite(rate)
        || min < 0 || max < min || rate < 0 || rate > 1) return 'Service fee not published';
    if (min === 0 && rate === 0) return 'No service fee';
    const percent = Number((rate * 100).toFixed(8));
    return `${percent}% service fee · Min ${min / 1000} sats · Max ${max / 1000} sats`;
}

export async function setupDelegates(view, lifecycle) {
    const config = await getConfig();
    const relays = await getRelays();
    if (!lifecycle.active) return;
    const input = view.querySelector('[name="delegate"]');
    const cards = view.querySelector('[data-field="delegate-cards"]');
    const warning = view.querySelector('[data-field="delegate-trust-warning"]');
    const status = view.querySelector('[data-field="delegate-search-status"]');
    const identity = key => key.startsWith('npub1') ? key : NostrAds.publicKeyToBech32(key);
    const verified = new Set((config.verified_delegates ?? []).map(identity));
    const otherDelegate = config.testmode ? config.default_delegate : config.testmode_config?.default_delegate;
    const excludedIdentity = otherDelegate ? identity(otherDelegate) : null;
    const candidates = new Map();
    const latest = new Map();
    function accept(event) {
        const key = identity(event.pubkey);
        if (key === excludedIdentity) return;
        const prior = latest.get(key);
        if (prior && (prior.created_at > event.created_at ||
            (prior.created_at === event.created_at && prior.id <= event.id))) return;
        latest.set(key, event);
        const profile = decodeProfile(event);
        if (profile) candidates.set(key, profile);
        else candidates.delete(key);
    }
    const retry = view.querySelector('[data-field="refresh-delegate"]');
    let pending = null;
    let selected;
    lifecycle.cleanup.push(() => {
        pending?.close();
        pending = null;
    });
    const matches = key => {
        try { return identity(input.value.trim().toLowerCase()) === identity(key); }
        catch (_) { return false; }
    };
    const approved = key => verified.has(identity(key));
    function render() {
        view.dispatchEvent(new Event('nostrads:delegate-selection'));
        if (candidates.size && !status.textContent.startsWith('Loading')) status.textContent = '';
        cards.replaceChildren();
        const sorted = [...candidates.values()].sort((a, b) =>
            Number(approved(b.pubkey)) - Number(approved(a.pubkey))
            || (a.display_name || a.name || a.pubkey).localeCompare(b.display_name || b.name || b.pubkey)
            || a.pubkey.localeCompare(b.pubkey));
        for (const item of sorted) {
            const card = document.createElement('article');
            card.className = 'delegate-card';
            card.dataset.pubkey = item.pubkey;
            card.classList.toggle('is-selected', matches(item.pubkey));
            const select = document.createElement('button');
            select.type = 'button';
            select.disabled = input.disabled;
            select.className = 'delegate-select';
            select.setAttribute('aria-pressed', String(matches(item.pubkey)));
            const name = document.createElement('strong');
            name.textContent = item.display_name || item.name || `${identity(item.pubkey).slice(0, 16)}…`;
            select.appendChild(name);
            if (approved(item.pubkey)) {
                const badge = document.createElement('span');
                badge.className = 'delegate-verified';
                badge.textContent = 'Verified';
                badge.title = 'Approved by NostrAds';
                select.appendChild(badge);
            }
            const description = document.createElement('span');
            description.textContent = item.about || 'No description published.';
            description.className = 'delegate-description';
            select.appendChild(description);
            const fees = document.createElement('span');
            fees.className = 'delegate-fees';
            fees.textContent = feeDescription(item);
            select.appendChild(fees);
            select.addEventListener('click', () => {
                if (input.disabled) return;
                input.value = item.pubkey;
                input.dispatchEvent(new Event('input', {bubbles: true}));
            });
            if (confirmationEndpoint(item)) {
                const capability = document.createElement('span');
                capability.className = 'delegate-fees';
                capability.textContent = 'Website click confirmation';
                select.appendChild(capability);
            }
            card.appendChild(select);
            const website = safeLinkUrl(item.website);
            if (website) {
                const link = document.createElement('a');
                link.className = 'delegate-website';
                link.href = website;
                link.target = '_blank';
                link.rel = 'noopener noreferrer';
                link.textContent = new URL(website).hostname;
                card.appendChild(link);
            }
            cards.appendChild(card);
        }
    }
    async function update(force = false) {
        const pubkey = input.value.trim().toLowerCase();
        if (force !== true && selected === pubkey) return;
        selected = pubkey;
        pending?.close();
        pending = null;
        const excluded = otherDelegate && matches(otherDelegate);
        input.setCustomValidity(excluded ? (config.testmode
            ? 'The production delegate is available in the production console.'
            : 'The demo delegate is available in the demo console.') : '');
        warning.hidden = !pubkey || [...verified].some(matches);
        retry.hidden = excluded || !/^(?:[0-9a-f]{64}|npub1[a-z0-9]{58})$/.test(pubkey);
        if (retry.hidden) {
            render();
            return;
        }
        const network = NostrAds.newConsoleNetwork();
        pending = network;
        retry.disabled = true;
        render();
        try {
            const {profiles} = await network.lookupDelegate(relays, pubkey);
            if (lifecycle.active && pending === network) {
                for (const event of profiles) if (matches(event.pubkey)) accept(event);
            }
        } catch (_) {
            // The signed directory may still have the selected delegate.
        } finally {
            network.close();
            if (lifecycle.active && pending === network) {
                pending = null;
                retry.disabled = false;
                render();
            }
        }
    }
    retry.addEventListener('click', () => update(true));
    input.addEventListener('input', update);
    input.addEventListener('change', update);
    const initial = update();
    status.textContent = 'Loading delegates…';
    const directory = loadDelegateDirectory().then(events => {
        if (!lifecycle.active) return;
        for (const event of events) accept(event);
        status.textContent = candidates.size ? '' : 'No delegates found on these relays. You can enter a public key below.';
        render();
    }).catch(() => {
        if (lifecycle.active) status.textContent = 'Could not load delegates. You can enter a public key below.';
    });
    function getProfile(key) {
        try { return candidates.get(identity(key)) ?? null; }
        catch (_) { return null; }
    }
    return {
        ready: () => getProfile(input.value.trim().toLowerCase()) ? Promise.resolve() : Promise.all([initial, directory]),
        isChecking: () => Boolean(pending),
        getProfile,
        getSelectedProfile: () => getProfile(input.value.trim().toLowerCase()),
    };
}
