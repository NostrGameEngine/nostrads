import SharedExecutorClient from './sharedexecutor/SharedExecutorClient.js';
import Renderer from './ad-render.js';

async function getId() {
    try {
        if (typeof indexedDB === 'undefined') {
            throw new Error('IndexedDB is not available');
        }
        // console.log("Using IndexedDB for counter");            
        return new Promise((resolve) => {
            const request = indexedDB.open("nostrads", 1);

            request.onupgradeneeded = (event) => {
                const db = event.target.result;
                if (!db.objectStoreNames.contains('counters')) {
                    db.createObjectStore('counters', { keyPath: 'id' });
                }
            };

            request.onsuccess = (event) => {
                const db = event.target.result;
                const transaction = db.transaction(['counters'], 'readwrite');
                const store = transaction.objectStore('counters');

                const countRequest = store.get('instanceCounter');
                countRequest.onsuccess = () => {
                    let counter = 1;
                    if (countRequest.result) {
                        counter = countRequest.result.value + 1;
                    }
                    store.put({id: "instanceCounter",
                         value: counter });
                    resolve(counter);
                };

                countRequest.onerror = () => {
                    resolve(Date.now());
                };
            };

            request.onerror = () => {
                resolve(Date.now());
            };
        });
    } catch (e) {
        console.warn("Using fallback for ID generation:", e);
        // Fallback if IndexedDB is not available
        return Date.now();
    }
}
 



async function getInput(el, globalOptions) {
    const attrList = [
        "appKey", //str (required)
        "priceSlot", // str (optional)
        "mimeTypes", // csv (required)
        "category", // csv (optional)
        "languages", // csv (optional)
        "advertisersWhitelist", // csv (optional)
        "moderatorRules", // CSV of NIP-32 namespace=value pairs
        "moderatorKey" // npub or hex (optional)
    ];

    const adspaceInput = {};
    for (const attr of attrList) {
        const value = el.getAttribute("nostrads-"+attr);
        if (value !== null) {
            if (attr === "mimeTypes" || attr === "category" || attr === "languages" || attr === "advertisersWhitelist" || attr === "moderatorRules") {
                adspaceInput[attr] = value.split(',').map(s => s.trim());
            } else {
                adspaceInput[attr] = value;
            }
        }
    }

    // calculate width and height from the element visible dimensions
    const rect = el.getBoundingClientRect();
    adspaceInput.width = Math.floor(rect.width);
    adspaceInput.height = Math.floor(rect.height);
    if (!adspaceInput.width || !adspaceInput.height) {
        return null;
    }

    // get uid
    let uid = el.getAttribute("nostrads-uid");
    if (!uid) {
        uid = (await getId()) + "-" + Date.now();
        el.setAttribute("nostrads-uid", uid);
    } else {
        uid = uid.trim();
    }
    if (!/^[A-Za-z0-9_-]{1,128}$/.test(uid)) {
        throw new Error("Invalid nostrads-uid");
    }
    adspaceInput.uid = uid;

    if (!adspaceInput.appKey) {
        adspaceInput.appKey = globalOptions?.appKey;
    }

    
    if(!adspaceInput.priceSlot){
        adspaceInput.priceSlot = globalOptions.priceSlot ?? "BTC1_000";
    }

    if(!adspaceInput.category){
        adspaceInput.category = globalOptions.category ?? [];
    }
    adspaceInput.requireCategory = globalOptions.requireCategory === true;
    if (adspaceInput.requireCategory && !adspaceInput.category.length) {
        throw new Error("Select at least one required category");
    }

    if(!adspaceInput.languages){
        adspaceInput.languages = globalOptions.languages ?? [];
    }

    if (!adspaceInput.advertisersWhitelist){
        adspaceInput.advertisersWhitelist = globalOptions.advertisersWhitelist ?? [];
    }

    adspaceInput.moderatorRules ??= globalOptions.moderatorRules;
    if (!adspaceInput.moderatorKey) {
        adspaceInput.moderatorKey = globalOptions.moderatorKey ?? '';
    }
    
    const rules = adspaceInput.moderatorRules;
    if ((adspaceInput.moderatorKey || rules != null) &&
        (!adspaceInput.moderatorKey || !Array.isArray(rules) || !rules.length || rules.length > 128 ||
            !rules.every(rule => /^[A-Za-z0-9][A-Za-z0-9._:/-]{0,159}=[A-Za-z0-9][A-Za-z0-9._:/-]{0,159}$/.test(rule)))) {
        throw new Error("Invalid moderation settings for this placement");
    }
    if(!adspaceInput.mimeTypes || adspaceInput.mimeTypes.length === 0){
        adspaceInput.mimeTypes = globalOptions.mimeTypes ?? ["image/gif", "image/png", "image/jpeg", "text/plain"];
    }
  
    return adspaceInput;
}


async function prepareSpace(el, client, timeout) {
    const {executor, spacesList, globalOptions} = client;
    if (client.closed) return;
    await new Promise(resolve => requestAnimationFrame(resolve));
    const retryDelay = timeout ? Math.floor(Math.min(timeout * 1.8, 20000)) : 1500;
    let props = null;
    try {
        const adspaceInput = await getInput(el, globalOptions);
        if (client.closed || !adspaceInput || !el.isConnected) return;

        const previous = spacesList[adspaceInput.uid];
        const exists = !!previous;
        previous?.[2]?.dispose?.();
        props = {
            offerId: null,
            retryTimer: null,
            renderDisposers: [],
            disposed: false,
            dispose() {
                if (this.disposed) return;
                this.disposed = true;
                if (this.retryTimer !== null) clearTimeout(this.retryTimer);
                this.renderDisposers.forEach(dispose => dispose());
                this.renderDisposers = [];
                if (this.offerId) executor.invoke("cancelAd", this.offerId).catch(() => {});
            }
        };
        spacesList[adspaceInput.uid] = [el, adspaceInput, props];
        const isCurrent = () => spacesList[adspaceInput.uid]?.[2] === props && !props.disposed;
        const retry = () => {
            if (!isCurrent() || props.retryTimer !== null) return;
            props.retryTimer = setTimeout(() => {
                props.retryTimer = null;
                if (isCurrent()) prepareSpace(el, client, retryDelay);
            }, retryDelay);
        };

        if (!exists) await executor.invoke("registerAdspace", adspaceInput);
        if (!isCurrent()) return;

        const [ad, offerId, imageUrl] = await executor.invoke("loadAd", adspaceInput);
        if (!isCurrent()) {
            await executor.invoke("cancelAd", offerId);
            return;
        }
        props.offerId = offerId;
        props.renderDisposers = Renderer.renderEvent(el, ad, async () => {
            if (!isCurrent() || props.offerId !== offerId) return;
            const confirmed = await executor.invoke("confirmAd", offerId);
            if (confirmed !== true) throw new Error("Worker did not confirm the ad offer");
            props.offerId = null;
        }, async (error) => {
            if (!isCurrent() || props.offerId !== offerId) return;
            console.error("Error rendering ad for element:", el, error);
            const cancelled = await executor.invoke("cancelAd", offerId);
            props.offerId = null;
            retry();
            if (cancelled !== true) throw new Error("Worker did not cancel the ad offer");
        }, {
            offerId,
            verifyImage: globalOptions.verifyImage === true,
            allowedImageOrigins: client.allowedImageOrigins,
            imageUrl
        });
    } catch (e) {
        console.error("Error preparing ad space for element:", el, e);
        if (props && !props.disposed) {
            props.retryTimer = setTimeout(() => {
                props.retryTimer = null;
                if (!props.disposed) prepareSpace(el, client, retryDelay);
            }, retryDelay);
        }
    }
}

async function releaseSpace(el, {executor, spacesList}) {
    const uid = el.getAttribute("nostrads-uid")?.trim();
    const entry = uid ? spacesList[uid] : null;
    if (!entry) return;
    const adspaceInput = entry[1];
    entry[2]?.dispose?.();
    delete spacesList[uid];
    try {
        await executor.invoke("unregisterAdspace", adspaceInput);
    } catch (e) {
        console.error("Error unregistering adspace for element:", el, e);
    }

}

async function onPing({executor, spacesList}) {
    for(const [el,adspaceInput] of Object.values(spacesList)){
        try {
            await executor.invoke("pong", adspaceInput.uid);
        } catch (e) {
            console.error("Error pinging adspace for element:", el, e);
        }
    }
}

async function onInvalidatedAd(offerId, client) {
    for (const [el, , props] of Object.values(client.spacesList)) {
        if (props.offerId === offerId) {
            await prepareSpace(el, client);
            break;
        }
    }
}

async function auto(globalOptions, element) {
    // rerun method if not ready yet
    if (element == null) {
        return new Promise((resolve, reject) => {
            // when window is loaded or immediately if already loaded
            if (document.readyState === 'loading') {
                window.addEventListener("load", () => {
                    auto(globalOptions, document.body).then(resolve).catch(reject);
                }, {once: true});
                return;
            } else {
                auto(globalOptions, document.body).then(resolve).catch(reject);
            }
        });
    }


    // load default global options
    if (!globalOptions) globalOptions={};
    

    if (!globalOptions.appKey) {
        throw new Error("App key is required. Please provide a valid appKey in globalOptions.");
    }
    
    if (!globalOptions.relays && globalOptions.devMode) {
        globalOptions = {...globalOptions, relays: ["wss://nostr.rblb.it"]};
    }

    // Each initialization owns its worker and its image policy, even on a shared page.
    const executor = new SharedExecutorClient(globalOptions.worker ?? 'nostrads-worker.js', {type: 'module'});
    const client = {executor, spacesList: Object.create(null), globalOptions, closed: false};
    executor.registerCallback("invalidateAd", id => onInvalidatedAd(id, client));
    executor.registerCallback("ping", () => onPing(client));
    try {
        client.allowedImageOrigins = await executor.invoke("initDisplay", globalOptions);
    } catch (error) {
        executor.close();
        throw error;
    }

    // load and unload ads for existing elements
    const slotsInNode = (node) => {
        if (node.nodeType !== Node.ELEMENT_NODE) return [];
        const slots = [];
        if (node.matches('.nostr-ddspace')) slots.push(node);
        slots.push(...node.querySelectorAll('.nostr-ddspace'));
        return slots;
    };
    const observer = new MutationObserver((mutations) => {
        mutations.forEach(async (mutation) => {
            for (const node of mutation.addedNodes) {
                for (const slot of slotsInNode(node)) {
                    try {
                        await prepareSpace(slot, client);
                    } catch (e) {
                        console.error("Error processing added node:", e);
                    }
                }
            }
            for (const node of mutation.removedNodes) {
                for (const slot of slotsInNode(node)) {
                    try {
                        await releaseSpace(slot, client);
                    } catch (e) {
                        console.error("Error processing removed node:", e);
                    }
                }
            }
        });
    });
    
    observer.observe(element, {
        childList: true,
        subtree: true
    });

    await Promise.all(Array.from(element.querySelectorAll('.nostr-ddspace')).map(async (el) => {
        try {
            await prepareSpace(el, client);
        } catch (e) {
            console.error("Error loading ad for element:", el, e);
        }
    }));

    return async () => {
        if (client.closed) return;
        client.closed = true;
        observer.disconnect();
        await Promise.all(Object.values(client.spacesList).map(([el]) => releaseSpace(el, client)));
        executor.close();
    };
}

export default auto;

if (typeof module !== 'undefined' && module.exports) {
    // For Node.js or CommonJS environments
    module.exports = auto;
}
