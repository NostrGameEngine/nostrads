import {getSession, createClient} from './session.js?v=0c3e4614e191b7e0edaa6e58ace09870e80c0af7';
import {getConfig, getRelays, getBlossomEndpoints} from './options.js?v=0c3e4614e191b7e0edaa6e58ace09870e80c0af7';
import {newCampaignId, campaignIdentity, groupCampaigns} from './campaigns.js?v=0c3e4614e191b7e0edaa6e58ace09870e80c0af7';
import {getAds, deleteAd} from './adstore.js?v=0c3e4614e191b7e0edaa6e58ace09870e80c0af7';

// One replaceable, self-encrypted record per creative. File fragments use independent
// keys so a failed update can never overwrite the last complete draft.
const id = /^[0-9a-f]{64}$/;
const tag = (event, name) => event.tags.find(row => row[0] === name)?.[1];
const scope = async () => 'nostrads:' + ((await getConfig()).testmode ? 'demo' : 'live');
const partSize = 32768;
const maxParts = 512;

function latest(events, prefix) {
    const records = new Map();
    for (const event of events) {
        const key = tag(event, 'd');
        if (event.pubkey !== getSession()?.pubkey || !key?.startsWith(prefix + ':') ||
            !id.test(key.slice(prefix.length + 1))) continue;
        const old = records.get(key);
        if (!old || old.created_at < event.created_at ||
            (old.created_at === event.created_at && event.id < old.id)) records.set(key, event);
    }
    return records;
}

async function write(client, key, data, previous = 0) {
    const message = data === null ? '' : JSON.stringify({key, data});
    if (new TextEncoder().encode(message).length > 65535) throw new Error('This draft exceeds the encrypted record limit.');
    const event = await client.savePrivate(key, message, previous);
    if (tag(event, 'd') !== key || event.pubkey !== getSession()?.pubkey) throw new Error('The active account changed.');
    return event;
}

async function read(client, event) {
    const {key, data} = JSON.parse(await client.openPrivate(event));
    if (tag(event,'d') !== key) throw new Error('Unexpected private campaign key.');
    return data;
}

async function storeFile(client, file, prefix) {
    if (file.size > partSize * maxParts) throw new Error('Use an image smaller than 16 MB to save a private draft.');
    const keys = [];
    for (let offset = 0; offset < file.size; offset += partSize) {
        const bytes = new Uint8Array(await file.slice(offset, offset + partSize).arrayBuffer());
        const key = prefix + ':file:' + newCampaignId();
        await write(client, key, btoa(String.fromCharCode(...bytes)));
        keys.push(key);
    }
    return {name:file.name, type:file.type, keys};
}

async function loadFile(client, file) {
    const prefix = await scope() + ':file';
    if (!Array.isArray(file.keys) || file.keys.length > maxParts ||
        file.keys.some(key => !key.startsWith(prefix + ':') || !id.test(key.slice(prefix.length + 1)))) {
        throw new Error('Invalid private image.');
    }
    const parts = [];
    for (let i = 0; i < file.keys.length; i += 32) {
        const keys = file.keys.slice(i, i + 32);
        const events = latest(await client.listPrivate(prefix, keys), prefix);
        for (const key of keys) {
            const event = events.get(key);
            if (!event) throw new Error('Part of the private image is missing. Check the original relays and retry.');
            const encoded = await read(client, event);
            parts.push(Uint8Array.from(atob(encoded), byte => byte.charCodeAt(0)));
        }
    }
    return new File(parts, file.name, {type:file.type});
}

// The quick preview only needs the creative, never the wallet or server secret.
export async function loadDraftImage(file, signal) {
    const owner = getSession();
    const [relays, endpoints] = await Promise.all([getRelays(),getBlossomEndpoints()]);
    if (!owner || owner !== getSession() || signal.aborted) throw new Error('Preview closed.');
    const client = createClient(relays, endpoints);
    const close = () => client.close();
    signal.addEventListener('abort', close, {once:true});
    try {
        return await loadFile(client, file);
    } finally {
        signal.removeEventListener('abort', close);
        if (!signal.aborted) close();
    }
}

export async function saveDraft(client, campaign, card, uploaded = null) {
    const {values, file} = card.snapshot();
    const prefix = await scope();
    const key = card.stored?.key || prefix + ':draft:' + newCampaignId();
    if (uploaded) values.payload = uploaded;
    // Reserve the public bid identifier before publication. If the tab closes after
    // publishing, the dashboard can still recognize the live ad and avoid a second start.
    const adId = card.confirmation.d;
    const data = {state:'draft', campaign, values, adId, order:card.order, confirmation:card.confirmation.snapshot(),
        replaces:card.replaces?.id, paused:card.stored?.data.paused};
    if (file && !uploaded) {
        data.file = file === card.savedFile && card.stored?.data.file
            ? card.stored.data.file : await storeFile(client, file, prefix);
    }
    const event = await write(client, key, data, card.stored?.event.created_at);
    card.stored = {key, event, data};
    card.savedFile = data.file ? file : null;
    invalidateCampaigns();
}

export async function retireDraft(client, record) {
    if (!record) return;
    await write(client, record.key, null, record.event.created_at);
    invalidateCampaigns();
}

export async function pauseCreatives(client, items, ensureCurrent) {
    const prefix = await scope();
    const prepared = [];
    // Make every selected creative recoverable before asking for the first deletion.
    for (const item of items) {
        ensureCurrent();
        const bid = item.event;
        if (item.status !== 'published' || bid.pubkey !== getSession()?.pubkey) throw new Error('Refresh this campaign first.');
        const key = item.stored?.key || prefix + ':draft:' + newCampaignId();
        const data = {state:'paused', campaign:campaignIdentity(bid, JSON.parse(bid.content).description), paused:bid};
        const event = await write(client, key, data, item.stored?.event.created_at);
        item.stored = {key, data, event};
        prepared.push(item.stored);
        invalidateCampaigns();
    }
    for (const record of prepared) {
        ensureCurrent();
        await client.cancel(record.data.paused.id);
        await deleteAd(record.data.paused.id);
        invalidateCampaigns();
    }
    return prepared;
}

export async function within(promise, milliseconds) {
    let timer;
    try {
        return await Promise.race([promise, new Promise((_, reject) => {
            timer = setTimeout(() => reject(new Error('Campaign lookup timed out.')), milliseconds);
        })]);
    } finally { clearTimeout(timer); }
}

export async function paymentSettings(client, event) {
    try { return {settings: await within(client.getCreativeSettings(event), 10000)}; }
    catch { return {paymentError:true}; }
}

export function bidContext(event, mode, live = false) {
    const content = JSON.parse(event.content);
    if (tag(event,'k') === 'click') {
        content.interaction_confirmation = content.click_confirmation === true;
        if (content.interaction_confirmation) {
            const target = new URL(content.link);
            target.searchParams.delete('nostrads_offer');
            target.searchParams.delete('nostrads_creative');
            content.link = target.href;
        }
    }
    return {mode, event, live, content, campaign:campaignIdentity(event, content.description)};
}

export async function restoreDraft(client, item) {
    const {data} = item.stored;
    if (data.state === 'paused') return {
        ...bidContext(data.paused, 'resume'), ...await paymentSettings(client, data.paused), stored:item.stored
    };
    return {mode:'draft', event:{}, content:{}, stored:item.stored,
        draft:{values:data.values, file:data.file ? await loadFile(client, data.file) : null}};
}

function addPrivate(groups, records) {
    const byId = new Map(groups.map(group => [group.id,group]));
    const published = new Map(groups.flatMap(group => group.creatives.map(item => [tag(item.event, 'd'), item.event.id])));
    records.sort((a,b) => (a.data.order ?? 0) - (b.data.order ?? 0));
    for (const record of records) {
        const {campaign, values, paused, replaces, state} = record.data;
        if (record.data.adId && published.has(record.data.adId) && published.get(record.data.adId) !== replaces) continue;
        const group = byId.get(campaign.id) || {...campaign, creatives:[]};
        const original = paused?.id || replaces;
        const existing = original && group.creatives.find(item => item.event?.id === original);
        if (existing) {
            existing.stored = record;
            if (existing.live && paused) continue;
            if (existing.live && replaces) {
                existing.edited = true;
                continue;
            }
            group.creatives.splice(group.creatives.indexOf(existing),1);
        }
        const content = values ? {description:values.description, bid:Number(values.bid)*1000, payload:values.payload}
            : JSON.parse(paused.content);
        const format = values?.mimeType || tag(paused,'m');
        const expiry = values ? Date.parse(values.expire_at)/1000 : Number(tag(paused, 'expiration'));
        group.creatives.push({stored:record, status:paused ? 'paused' : state, live:false, event:paused || null,
            title:content.description || 'Untitled creative', campaign, content, expiry,
            size:values?.size || tag(paused,'s'), format:format?.startsWith('image/') ? 'image' : 'text'});
        byId.set(campaign.id, group);
    }
    return [...byId.values()];
}

async function privateList(client) {
    const name = await scope() + ':draft';
    const records = [];
    let failed = false;
    try {
        const events = latest(await client.listPrivate(name), name);
        for (const [key,event] of events) {
            if (!event.content) continue;
            try {
                const data = await read(client, event);
                if (!id.test(data.campaign?.id) || typeof data.campaign.name !== 'string' ||
                    !['draft','paused'].includes(data.state) || (data.paused && data.paused.pubkey !== getSession()?.pubkey)) {
                    throw new Error('Invalid campaign data');
                }
                records.push({key, event, data});
            } catch { failed = true; }
        }
    } catch { failed = true; }
    return {records, failed};
}

let cache;
export function invalidateCampaigns() {
    action = null;
    clearTimeout(cache?.expiry);
    cache = null;
}
for (const type of ['nostrads:session','nostrads:network','pagehide']) window.addEventListener(type, invalidateCampaigns);

// The dashboard and editor share one short-lived, account-scoped relay snapshot.
// Keep decrypted records in memory only, and refresh explicitly after mutations.
export async function loadCampaigns({refresh = false, onPublic} = {}) {
    const account = getSession();
    if (!account) throw new Error('Log in to manage campaigns.');
    if (!refresh && cache?.account === account && cache.until > Date.now()) return cache.promise;
    const entry = {account, until:Infinity};
    invalidateCampaigns();
    cache = entry;
    entry.promise = (async () => {
        const [relays, endpoints, saved] = await Promise.all([getRelays(),getBlossomEndpoints(),getAds()]);
        if (getSession() !== account) throw new Error('Account changed.');
        const client = createClient(relays, endpoints);
        const partial = new Map();
        const withdrawn = new Set();
        const keep = event => !withdrawn.has(event?.id);
        const snapshot = bids => groupCampaigns(account.pubkey, saved.filter(keep), bids.filter(keep));
        let timer;
        let collecting = true;
        // Coalesce bursts from multiple relays. A late withdrawal also removes a row
        // already shown in the provisional list, including any locally cached copy.
        function changed() {
            if (!onPublic || timer || !collecting) return;
            timer = setTimeout(() => {
                timer = null;
                if (entry === cache && getSession() === account) onPublic(snapshot([...partial.values()]));
            }, 50);
        }
        function receive(event) {
            if (partial.has(event.id)) return;
            partial.set(event.id,event);
            changed();
        }
        function withdraw(event) {
            if (!event.tags.some(([name, value]) => name === 'k' && value === '30100')) return;
            for (const [name, value] of event.tags) {
                if (name === 'e') withdrawn.add(value);
            }
            changed();
        }
        try {
            const pending = within(privateList(client), 30000)
                .catch(() => ({records:[], failed:true}));
            const [bids, cancellations] = await Promise.allSettled([
                within(client.list(onPublic ? receive : null), 15000),
                within(client.listWithdrawals(withdraw), 15000)
            ]);
            collecting = false;
            clearTimeout(timer);
            if (account !== getSession()) throw new Error('Account changed.');
            const failed = bids.status === 'rejected' || cancellations.status === 'rejected';
            for (const event of cancellations.value || []) withdraw(event);
            const groups = snapshot(bids.value || [...partial.values()]);
            if (groups.length) onPublic?.(groups);
            const {records,failed:privateFailed} = await pending;
            if (account !== getSession()) throw new Error('Account changed.');
            return {groups:addPrivate(groups, records),failed,privateFailed};
        } finally {
            collecting = false;
            clearTimeout(timer);
            client.close();
        }
    })();
    try {
        const result = await entry.promise;
        // Count cache lifetime from completion. Editor navigation must reuse an in-flight lookup.
        if (entry === cache) {
            entry.until = Date.now() + 15000;
            entry.expiry = setTimeout(() => { if (entry === cache) invalidateCampaigns(); }, 15000);
        }
        return result;
    }
    catch (error) { if (entry === cache) invalidateCampaigns(); throw error; }
}

let action;
export function openCampaign(group, start = false, target = '', provisional = false) {
    // Only the exact private revisions confirmed in the dashboard may be started.
    action = {id:group.id, account:getSession()};
    if (start) action.revisions = new Set(start.map(item => item.stored.event.id));
    // The final snapshot can replace public items with private drafts. Freeze just
    // the public rows the advertiser actually saw and never put them in the URL.
    if (provisional) action.snapshot = {...group, creatives:group.creatives.map(item => ({...item}))};
    location.hash = 'edit?' + new URLSearchParams({campaign:group.id, ...(target ? {focus:target} : {})});
}
export function takeCampaign(id) {
    const requested = action;
    action = null;
    return requested?.account === getSession() && requested.id === id ? requested : null;
}
