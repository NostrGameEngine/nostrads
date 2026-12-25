import {bidNonce} from './bid-work.mjs';
import * as _Binds from './nostr-ads.js';

const { AdvertiserClientWrapper, DisplayClientWrapper, generatePrivateKey, getPublicKey, publicKeyToBech32 } = _Binds;


const invoke = (start) => new Promise((resolve, reject) => {
    start((result, error) => error ? reject(new Error(error)) : resolve(result));
});

const newAdvertiserClient = function (relays, auth, blossomEndpoints) {
    const ads = new AdvertiserClientWrapper(
        relays ?? _Binds.defaultRelays(),
        auth,
        blossomEndpoints ?? _Binds.defaultBlossomServers()
    );
    return {
        close: () => ads.close(),
        publish: async (bid, progress, onRelays = null) => {
            const work = (json, bits, done) => {
                bidNonce(JSON.parse(json), bits, progress).then(
                    nonce => done(nonce, null),
                    error => done(null, error.message)
                );
            };
            // UI errors must not change the result of a signed publication.
            const report = onRelays && ((accepted, failed, total) => {
                try { onRelays(accepted, failed, total); }
                catch (error) { console.error('Relay progress callback failed', error); }
            });
            return new Promise((resolve, reject) => {
                ads.publishNewBid(bid, work, report, (ev, error) => {
                    if (!error) {
                        resolve(ev);
                    } else {
                        reject(error);
                    }
                });
            });
        },
        getCreativeSettings: event => invoke(done => ads.getCreativeSettings(JSON.stringify(event), done)),
        savePrivate: (key, data, previous = 0) => invoke(done => ads.savePrivate(key, data, previous, done)),
        openPrivate: event => invoke(done => ads.openPrivate(JSON.stringify(event), done)).then(result => result.data),
        listPrivate: (scope, keys = []) => invoke(done => ads.listPrivate(scope, keys, done)),
        listWithdrawals: (onEvent = null) => invoke(done => ads.listWithdrawals(onEvent, done)),
        getConfirmationSetup: (event) => new Promise((resolve, reject) => {
            ads.getConfirmationSetup(JSON.stringify(event), (result, error) => error ? reject(new Error(error)) : resolve(result));
        }),
        cancel: eventId => new Promise((resolve, reject) => {
            ads.cancelBid(eventId, error => error ? reject(new Error(error)) : resolve());
        }),
        getPublicKey: async () => {
            return new Promise((resolve, reject) => {
                ads.getPublicKey((pubkey, error) => {
                    if (!error) {
                        resolve(pubkey);
                    } else {
                        reject(error);
                    }
                });
            });
        },
        uploadImage: async ({imageData,  mimeType}) => {
            return new Promise((resolve, reject) => {
                ads.uploadImage(imageData, mimeType,  (meta, error) => {
                    if (!error) {
                        resolve(meta);
                    } else {
                        reject(error);
                    }
                });
            }); 
        },
        deleteImage: async (hash) => {
            return new Promise((resolve, reject) => {
                ads.deleteImage(hash, (_,error) => {
                    if (!error) {
                        resolve();
                    } else {
                        reject(error);
                    }
                });
            });
        },
        getNip01Meta: async (pubkey) => {
            return new Promise((resolve, reject) => {
                ads.getNip01Meta(pubkey, (meta, error) => {
                    if (!error) {
                        resolve(meta);
                    } else {
                        reject(error);
                    }
                });
            });
        },
        list: (onEvent = null) => invoke(done => ads.listBids(onEvent, done))
    };
};



// All display workers sharing this storage partition use the same lock.
// In contexts without Web Locks, persistence remains best effort.
function lockRanking(acquired) {
    const fallback = () => acquired(() => {});
    try {
        const locks = globalThis.navigator?.locks;
        if (!locks) return fallback();
        locks.request('nostrads-ranking', () => new Promise(release => acquired(() => release())))
            .catch(fallback);
    } catch {
        fallback();
    }
}

const newDisplayClient = function (relays, auth, onInvalidatedAd, allowedImageOrigins = null) {
    if (allowedImageOrigins !== null && (!Array.isArray(allowedImageOrigins) ||
        !allowedImageOrigins.every(origin => typeof origin === 'string'))) {
        throw new TypeError('Expected an array of HTTPS image origins');
    }
    const ads = new DisplayClientWrapper(relays ?? _Binds.defaultRelays(), auth, onInvalidatedAd, allowedImageOrigins, lockRanking);

    return {
        close: () => ads.close(),
        allowedImageOrigins: Array.from(ads.getAllowedImageOrigins()),
        registerAdspace: async (adspaceInput) => {
            ads.registerAdspace(adspaceInput);
        },
        unregisterAdspace: async (adspaceInput) => {
            ads.unregisterAdspace(adspaceInput);
        },
        loadAd: async (adspaceInput, onShow) => {        
            return new Promise((resolve, reject) => {
                // TeaVM converts JS arrays before entering Java. An omitted array must be null.
                const input = {...adspaceInput, moderatorRules: adspaceInput.moderatorRules ?? null};
                ads.loadAd(input, onShow, (msg)=>{
                    resolve();
                }, (error) => {
                    reject(error);
                });

            });
        }
    };
}


export const newSignerSession = () => new _Binds.SignerSession();

export const newConsoleNetwork = () => {
    const network = new _Binds.ConsoleNetwork();
    const invoke = (method, ...args) => new Promise((resolve, reject) => {
        network[method](...args, (result, error) => error ? reject(new Error(error)) : resolve(result));
    });
    return {
        close: () => network.close(),
        discoverDelegates: relays => invoke('discoverDelegates', relays),
        lookupDelegate: (relays, publicKey) => invoke('lookupDelegate', relays, publicKey),
        checkPaymentProfile: (relays, appKey) => invoke('checkPaymentProfile', relays, appKey),
        checkWalletBudget: connection => invoke('checkWalletBudget', connection)
    };
};

export default {
    defaultRelays: _Binds.defaultRelays,
    defaultBlossomServers: _Binds.defaultBlossomServers,
    newSignerSession,
    previewImageUrl: _Binds.previewImageUrl,
    newConsoleNetwork,
    newAdvertiserClient,
    newDisplayClient,
    getPublicKey,
    publicKeyToBech32,
    generatePrivateKey
};

if (typeof module !== 'undefined' && module.exports) {
    // For Node.js or CommonJS environments
    module.exports = {
        newAdvertiserClient,
        newDisplayClient,
        generatePrivateKey,
        getPublicKey,
        publicKeyToBech32
    };
}
