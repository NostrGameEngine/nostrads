const LINK_PROTOCOLS = new Set(["https:"]);
const IMAGE_PROTOCOLS = new Set(["https:"]);

function parseAbsoluteUrl(value) {
    if (typeof value !== "string" || value.length > 2048) return null;
    try {
        return new URL(value);
    } catch (_) {
        return null;
    }
}

export function safeLinkUrl(value) {
    const url = parseAbsoluteUrl(value);
    return url && LINK_PROTOCOLS.has(url.protocol) && !url.username && !url.password ? url.href : null;
}

export function safeImageUrl(value, allowedOrigins = []) {
    if (typeof value === "string" && value.startsWith("/") && typeof window !== "undefined") {
        try {
            const sameOriginUrl = new URL(value, window.location.origin);
            return sameOriginUrl.origin === window.location.origin ? sameOriginUrl.href : null;
        } catch (_) {
            return null;
        }
    }
    const url = parseAbsoluteUrl(value);
    if (!url || url.username || url.password) return null;
    if (
        IMAGE_PROTOCOLS.has(url.protocol) &&
        typeof window !== "undefined" &&
        allowedOrigins.includes(url.origin)
    ) return url.href;
    if (url.protocol === "blob:" && typeof window !== "undefined" && url.origin === window.location.origin) {
        return url.href;
    }
    return null;
}

function renderEvent(
    el,
    bid,
    successCallback,
    errorCallback,
    options = {}
) {
    const content = JSON.parse(bid.content);
    let link = content.link;
    const tags = bid.tags || [];
    if (!options.noLink) {
        const d = tags.find(tag => tag[0] === 'd')?.[1];
        const id = /^[0-9a-f]{64}$/;
        if (!id.test(options.offerId || '') || !id.test(bid.pubkey || '') || typeof d !== 'string' ||
            !d.trim() || d.length > 256 || !safeLinkUrl(link) || link.includes('$OFFER_ID') ||
            /(?:^|&)nostrads-bid-/.test(new URL(link).hash.slice(1))) {
            errorCallback('Missing accepted offer or invalid creative');
            return [];
        }
        const separator = link.includes('#') ? (link.endsWith('#') ? '' : '&') : '#';
        link += separator + 'nostrads-bid-author=' + bid.pubkey + '&nostrads-bid-d=' +
            encodeURIComponent(d) + '&nostrads-bid-offer=' + options.offerId;
    }
    const mimeType = tags.find(tag => tag[0] === 'm')?.[1];
    // Only the worker can resolve a signed image to a trusted download origin.
    const payload = mimeType?.startsWith("image/") ? options.imageUrl : content.payload;
    const description = content.description || "";
    const actionType = tags.find(tag => tag[0] === 'k')?.[1];
    const callToAction = content.call_to_action

    return render(
        el,
        {
            mimeType,
            payload,
            link,
            description,
            actionType,
            callToAction
        },
        successCallback,
        errorCallback,
        options
    );

}
function render(
    el, 
    {
        mimeType,
        payload,
        link,
        description,
        actionType,
        callToAction

    },
    successCallback,
    errorCallback,
    options = {}
){
    const disposer = [];
    const safeLink = safeLinkUrl(link);
    el.classList.toggle('nostr-ddspace-text', mimeType === 'text/plain');
    let rendered = false;
    let active = true;
    disposer.push(() => { active = false; });
    let successSent = false;

    const reportSuccess = () => {
        if (active && !successSent) {
            successSent = true;
            try {
                Promise.resolve(successCallback()).catch(error => errorCallback(`Ad confirmation failed: ${error}`));
            } catch (error) {
                errorCallback(`Ad confirmation failed: ${error}`);
            }
        }
    };
    const markRendered = () => {
        if (!active) return;
        rendered = true;
    };

    // Old bids can still be inspected in the advertiser's non-interactive preview.
    if (actionType !== "interaction" && !(options.noLink && actionType === "click")) {
        errorCallback("Unsupported ad action");
        return disposer;
    }

    if (!safeLink) {
        console.error("Unsafe ad link rejected");
        errorCallback("Unsafe ad link");
        return disposer;
    }

    if (mimeType === "image/jpeg" || mimeType === "image/png" || mimeType === "image/gif") {
        const safePayload = safeImageUrl(payload, options.allowedImageOrigins || []);
        if (!safePayload) {
            console.error("Unsafe image URL rejected");
            errorCallback("Unsafe image URL");
            return disposer;
        }
        el.textContent = '';
        el.style.backgroundImage = '';
        el.style.backgroundSize = "contain";
        el.style.backgroundRepeat = "no-repeat";
        el.style.backgroundPosition = "center";
        el.style.cursor = "pointer";

        let imageSource = safePayload;
        const image = new Image();
        image.referrerPolicy = "no-referrer";
        image.onload = () => {
            el.style.backgroundImage = `url("${imageSource}")`;
            markRendered();
        };
        image.onerror = () => errorCallback("Ad image failed to load");
        if (safePayload.startsWith("https:") || options.verifyImage) {
            const controller = new AbortController();
            disposer.push(() => controller.abort());
            fetchImage(safePayload, controller.signal, options.verifyImage).then(blob => {
                if (!active) return;
                imageSource = URL.createObjectURL(blob);
                disposer.push(() => URL.revokeObjectURL(imageSource));
                image.src = imageSource;
            }).catch(() => {
                if (active) errorCallback(options.verifyImage ? "Could not verify the image" : "Ad image failed to load");
            });
        } else {
            image.src = safePayload;
        }
        disposer.push(() => {
            image.onload = null;
            image.onerror = null;
            image.src = "";
        });
    } else if (mimeType === "text/plain") {
        el.style.backgroundImage = '';
        el.textContent = payload;
    } else {
        console.error("Unsupported mime type:", mimeType);
        errorCallback("Unsupported mime type: " + mimeType);
        return disposer;
    }



    let descriptionEl = el.querySelector('.nostr-ddspace-description');
    if (!descriptionEl) {
        descriptionEl = document.createElement('div');
        descriptionEl.className = 'nostr-ddspace-description';
        el.appendChild(descriptionEl);
    }

    descriptionEl.textContent = description || "";
    if (!description) {
        descriptionEl.style.visibility = 'hidden';
    } else {
        descriptionEl.style.visibility = 'visible';
    }

    let callToActionEl = el.querySelector('.nostr-ddspace-call-to-action');
    if (!callToActionEl) {
        callToActionEl = document.createElement('div');
        callToActionEl.className = 'nostr-ddspace-call-to-action';
        el.appendChild(callToActionEl);
    }

    if (callToAction) {
        callToActionEl.textContent = callToAction;
        callToActionEl.style.visibility = 'visible';
    } else {
        callToActionEl.textContent = "Learn More";
        callToActionEl.style.visibility = 'hidden';
    }

    let nostrIconEl = el.querySelector('.nostr-ddspace-icon');
    if (!nostrIconEl) {
        nostrIconEl = document.createElement('div');
        nostrIconEl.className = 'nostr-ddspace-icon';
        el.appendChild(nostrIconEl);
    }
 
    if (!options.noLink){
        const clickHandler = (e) => {
            if (e.type === 'keydown' && e.key !== 'Enter' && e.key !== ' ') return;
            e.preventDefault();
            e.stopPropagation();
            // Best-effort browser hygiene, not remote proof of human activity.
            if (!active || !rendered || !e.isTrusted) return;
            if (actionType === "interaction") {
                reportSuccess();
            }
            window.open(safeLink, '_blank', 'noopener,noreferrer');

        };
        el.addEventListener('click', clickHandler);
        el.addEventListener('keydown', clickHandler);
        const previousTabindex = el.getAttribute('tabindex');
        const previousRole = el.getAttribute('role');
        el.tabIndex = 0;
        el.setAttribute('role', 'link');
        disposer.push(() => {
            el.removeEventListener('click', clickHandler);
            el.removeEventListener('keydown', clickHandler);
            if (previousTabindex === null) el.removeAttribute('tabindex');
            else el.setAttribute('tabindex', previousTabindex);
            if (previousRole === null) el.removeAttribute('role');
            else el.setAttribute('role', previousRole);
        });
    }

    if (mimeType === "text/plain") markRendered();

    return disposer;
}

export default {
    render,
    renderEvent
};

// Load once, without redirecting the viewer or forwarding their cookies to an image host.
export async function fetchImage(url, signal, verify = false) {
    const request = {signal, credentials: "omit", referrerPolicy: "no-referrer", redirect: "error"};
    if (verify) {
        const hash = new URL(url).pathname.match(/\/([0-9a-f]{64})(?:\.[a-z0-9]+)?$/i)?.[1];
        if (!hash) throw new Error("Missing image digest");
        const bytes = hash.match(/../g).map(pair => parseInt(pair, 16));
        request.integrity = "sha256-" + btoa(String.fromCharCode(...bytes));
    }
    const response = await fetch(url, request);
    if (!response.ok) throw new Error("Image unavailable");
    return response.blob();
}
