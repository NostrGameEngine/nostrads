import NostrAds from '../nostr-ads.js?v=5534a488645d5c1f1e7c25c09fca48855aea7914';
import { safeImageUrl } from '../ad-render.js?v=5534a488645d5c1f1e7c25c09fca48855aea7914';
import { getSession } from './session.js?v=5534a488645d5c1f1e7c25c09fca48855aea7914';
let configRequest;
export function getConfig() {
    if (!configRequest) {
        configRequest = fetch(new URL('../config.json', import.meta.url), {cache: 'no-cache'}).then(async response => {
            if (!response.ok) throw new Error('Unable to load console configuration');
            const config = await response.json();
            const hostname = location.hostname;
            const publicDemo = hostname === 'demo.nostr-ads.ngengine.org';
            const publicProduction = hostname === 'nostr-ads.ngengine.org';
            return {...config, testmode: publicDemo || (!publicProduction && config.testmode === true)};
        }).catch(error => {
            configRequest = undefined;
            throw error;
        });
    }
    return configRequest;
}

export function defaultDelegate(config) {
    return config.testmode ? config.testmode_config?.default_delegate : config.default_delegate;
}

export async function localStorageKey(unit) {
    const pubkey = getSession()?.pubkey;
    const config = await getConfig();
    return 'nostrads' + (config.testmode ? '-test' : '') + (pubkey ? `-${pubkey}` : '') + '-' + unit;
}

function isEndpointList(value) {
    return Array.isArray(value) && value.length > 0 && value.every((item) => typeof item === 'string' && item.trim());
}

async function getEndpoints(unit, configField, fallback) {
    try {
        const saved = JSON.parse(localStorage.getItem(await localStorageKey(unit)));
        if (isEndpointList(saved)) return saved;
    } catch (_) {
        // Missing or outdated local settings use the configured defaults.
    }
    try {
        const config = await getConfig();
        const defaults = (config.testmode && config.testmode_config?.[configField]) || config[configField];
        if (isEndpointList(defaults)) return defaults;
    } catch (error) {
        console.warn('Could not load network settings; using built-in defaults.', error);
    }
    return Array.from(fallback());
}

export async function getRelays() {
    return getEndpoints('relays', 'default_relays', NostrAds.defaultRelays);
}

export async function getBlossomEndpoints() {
    return getEndpoints('blossom', 'default_blossom_relays', NostrAds.defaultBlossomServers);
}

export async function getImageOrigins() {
    const endpoints = await getBlossomEndpoints();
    const origins = endpoints.map((endpoint) => new URL(endpoint).origin);
    const config = await getConfig();
    for (const origin of [...origins]) {
        for (const cdn of config.blossom_image_origins?.[origin] ?? []) {
            origins.push(new URL(cdn).origin);
        }
    }
    if (getSession() && origins.includes('https://blossom.band')) {
        const npub = NostrAds.publicKeyToBech32(getSession().pubkey);
        origins.push(`https://${npub}.blossom.band`);
    }
    return [...new Set(origins)];
}

// Preview only origins selected for this account, without changing the saved bid.
export function previewImageUrl(value, origins) {
    const safe = safeImageUrl(value, origins);
    if (!safe) return null;
    const session = getSession();
    if (!session) return null;
    return NostrAds.previewImageUrl(safe, session.pubkey, origins);
}

function readEndpoints(input, protocol) {
    const endpoints = input.value.split('\n').map(line => line.trim()).filter(Boolean);
    if (!endpoints.length) throw new Error('Enter at least one address in each list or restore defaults.');
    for (const endpoint of endpoints) {
        const url = new URL(endpoint);
        if (!endpoint.startsWith(protocol + '//') || url.protocol !== protocol || !url.host ||
            url.username || url.password || url.hash || /\s/.test(endpoint)) {
            throw new Error('Enter a valid ' + protocol + '// address without credentials or a fragment.');
        }
    }
    return [...new Set(endpoints)];
}

function saveEndpoints(key, endpoints, defaults) {
    // Restoring defaults should also pick up future changes to the server list.
    if (JSON.stringify(endpoints) === JSON.stringify(defaults)) localStorage.removeItem(key);
    else localStorage.setItem(key, JSON.stringify(endpoints));
}

export default async function showSettingsDialog(view) {
    let dialog = view.querySelector('#settings-dialog');
    if (!dialog) {
        dialog = document.createElement('dialog');
        dialog.id = 'settings-dialog';
        dialog.innerHTML = `
            <h1>Settings</h1>
            <form method="dialog">
                <div>
                    <h3><label for="relay-set-textarea">Nostr relays</label></h3>
                    <p>Enter one wss:// URL per line. Include a relay your delegate also reads.</p>
                    <textarea id="relay-set-textarea" rows="8" cols="50"></textarea>
                </div>
                <div>
                    <h3><label for="blossom-set-textarea">Blossom servers</label></h3>
                    <p>Enter one HTTPS URL per line. Your Nostr key authorizes uploads to all listed servers.</p>
                    <textarea id="blossom-set-textarea" rows="5" cols="50"></textarea>
                </div>
            </form>
            <div class="dialog-buttons">
                <button type="submit">Save</button>
                <button type="button" id="restore-defaults">Restore defaults</button>
                <button type="reset">Cancel</button>
            </div>
        `;
        dialog.querySelector('#restore-defaults').addEventListener('click', async () => {
            const config = await getConfig();
            const defaults = config.testmode ? { ...config, ...config.testmode_config } : config;
            dialog.querySelector('#relay-set-textarea').value = defaults.default_relays.join('\n');
            dialog.querySelector('#blossom-set-textarea').value = defaults.default_blossom_relays.join('\n');
        });
        dialog.querySelector('button[type="submit"]').addEventListener('click', async (e) => {
            e.preventDefault();
            try {
                const relays = readEndpoints(dialog.querySelector('#relay-set-textarea'), 'wss:');
                const servers = readEndpoints(dialog.querySelector('#blossom-set-textarea'), 'https:');
                const defaults = await getConfig();
                const settings = defaults.testmode ? { ...defaults, ...defaults.testmode_config } : defaults;
                saveEndpoints(await localStorageKey('relays'), relays, settings.default_relays);
                saveEndpoints(await localStorageKey('blossom'), servers, settings.default_blossom_relays);
            } catch (error) {
                alert(error.message);
                return;
            }
            dialog.close();
            window.dispatchEvent(new Event('nostrads:network'));
        });
        const resetButton = dialog.querySelector('button[type="reset"]');
        resetButton.addEventListener('click', (e) => {
            e.preventDefault();
            dialog.close();
        });
        dialog.addEventListener('close', () => {
            dialog.remove();
        });
        view.appendChild(dialog);
    }
    dialog.querySelector('#relay-set-textarea').value = (await getRelays()).join('\n');
    dialog.querySelector('#blossom-set-textarea').value = (await getBlossomEndpoints()).join('\n');
    dialog.showModal();
}
