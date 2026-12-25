import Renderer, {safeLinkUrl, fetchImage} from '../ad-render.js?v=ce63cfeb3e6754879a9f554290c39896906be3f3';
import {getImageOrigins, previewImageUrl} from '../components/options.js?v=ce63cfeb3e6754879a9f554290c39896906be3f3';
import {loadDraftImage} from '../components/private-campaigns.js?v=ce63cfeb3e6754879a9f554290c39896906be3f3';

// Only sign a URL after a viewer can download and decode the image from an allowed origin.
export async function checkDelivery(url, file) {
    const source = previewImageUrl(url, await getImageOrigins());
    if (!source) throw new Error('The image host is not supported. Choose another Blossom server.');
    const controller = new AbortController();
    const timeout = setTimeout(() => controller.abort(), 12000);
    try {
        const image = await fetchImage(source, controller.signal);
        if (file) {
            const expected = new Uint8Array(await file.arrayBuffer());
            const actual = new Uint8Array(await image.arrayBuffer());
            if (actual.length !== expected.length || !expected.every((byte, i) => byte === actual[i])) {
                throw new Error('Different image');
            }
        }
        const probe = new Image();
        probe.src = URL.createObjectURL(image);
        try { await probe.decode(); }
        finally { URL.revokeObjectURL(probe.src); }
    } catch {
        throw new Error('Cannot load the image from ' + new URL(source).host + '. Retry or choose another Blossom server.');
    } finally { clearTimeout(timeout); }
}

function fitPreview(container, display, expanded) {
    if (!container.clientWidth) return;
    const width = parseFloat(display.style.width);
    const height = parseFloat(display.style.height);
    if (!(width > 0 && height > 0)) return;
    const maxHeight = expanded ? Math.max(80, window.innerHeight - 160) : 330;
    const scale = Math.min(expanded ? 2 : 1, container.clientWidth / width, maxHeight / height);
    display.style.transform = `scale(${scale})`;
    display.style.left = `${Math.max(0, (container.clientWidth - width * scale) / 2)}px`;
    container.style.height = `${Math.max(80, height * scale)}px`;
    display.style.top = `${Math.max(0, (80 - height * scale) / 2)}px`;
}

// This dialog stays on the dashboard. It never mounts an editor or requests an offer.
export function openPreview(item, origins) {
    const dialog = document.createElement('dialog');
    dialog.className = 'creative-preview-dialog';
    dialog.setAttribute('aria-label','Ad preview');
    dialog.innerHTML = `<div class="dialog-heading">
        <h2></h2><button type="button" class="text-button" aria-label="Close ad preview">✕</button>
    </div>
    <div data-field="previewContainer"><div data-field="preview" class="nostr-ddspace"></div></div>
    <p role="status" class="muted"></p>`;
    dialog.querySelector('h2').textContent = item.title;
    const container = dialog.querySelector('[data-field="previewContainer"]');
    const display = container.firstElementChild;
    const status = dialog.querySelector('[role="status"]');
    const size = item.size || '256x256';
    const [width,height] = size.split('x').map(Number);
    display.style.width = (width || 256) + 'px';
    display.style.height = (height || 256) + 'px';
    const observer = new ResizeObserver(() => fitPreview(container, display, true));
    const controller = new AbortController();
    const cleanup = [];
    function close() {
        if (controller.signal.aborted) return;
        controller.abort();
        observer.disconnect();
        for (const dispose of cleanup) dispose();
        dialog.close();
        dialog.remove();
    }
    function fail(message) {
        if (controller.signal.aborted) return;
        container.hidden = true;
        status.textContent = message;
    }
    async function show() {
        const draft = item.stored?.data;
        const values = !item.live && draft?.values;
        const options = {noLink:true, allowedImageOrigins:origins};
        if (item.format === 'image') {
            if (values && draft.file) {
                status.textContent = 'Opening private image…';
                const file = await loadDraftImage(draft.file, controller.signal);
                if (controller.signal.aborted) return;
                options.imageUrl = URL.createObjectURL(file);
                cleanup.push(() => URL.revokeObjectURL(options.imageUrl));
            } else {
                options.imageUrl = previewImageUrl(item.content.payload, origins);
                if (!options.imageUrl) return fail('Image unavailable on your configured Blossom servers.');
            }
        }
        status.textContent = size.replace('x',' × ') + (item.live ? '' : ' · ' + item.status);
        if (values) {
            const payload = options.imageUrl || values.payload;
            if (!payload) return fail('Add text or an image to preview this draft.');
            cleanup.push(...Renderer.render(display, {
                mimeType:values.mimeType, payload, description:values.description, callToAction:values.callToAction,
                link:safeLinkUrl(values.link) || 'https://example.com', actionType:'interaction'
            }, () => {}, fail, options));
        } else {
            cleanup.push(...Renderer.renderEvent(display, item.event, () => {}, fail, options));
        }
    }
    dialog.querySelector('button').onclick = close;
    dialog.onclose = close;
    document.body.append(dialog);
    dialog.showModal();
    observer.observe(container);
    fitPreview(container,display,true);
    show().catch(() => fail('Could not open this creative. Check your signer and relays.'));
    return close;
}

export function setupPreview(view, lifecycle, origins, signed) {
    const field = name => view.querySelector(`[data-field="${name}"]`);
    const input = name => view.querySelector(`[name="${name}"]`);
    const dialog = view.querySelector('dialog');
    const container = field('previewContainer');
    const display = field('preview');
    const status = field('preview-status');
    const inline = container.parentElement;
    const type = input('mimeType');
    const text = field('payloadText');
    const image = field('payloadImage');
    const size = input('size');
    let disposers = [];
    let local;
    let previousFile;
    let lastImage;
    let version = 0;

    const fit = () => fitPreview(container, display, dialog.open);
    const observer = new ResizeObserver(fit);
    observer.observe(container);
    field('open-preview').onclick = () => {
        dialog.querySelector('.expanded-preview').append(container);
        dialog.showModal();
        fit();
    };
    dialog.querySelector('button').onclick = () => dialog.close();
    dialog.onclose = () => { inline.insertBefore(container, status); fit(); };

    function render() {
        const content = signed && JSON.parse(signed.content);
        const tag = name => signed?.tags.find(row => row[0] === name)?.[1];
        const mimeType = tag('m') ?? type.value;
        const isText = mimeType === 'text/plain';
        const file = !signed && !isText ? image.files[0] : null;
        text.hidden = text.disabled = !isText;
        image.hidden = image.disabled = isText;
        image.required = !isText && !image.dataset.existingImageUrl;
        field('creative-label').htmlFor = isText ? text.id : image.id;
        field('existing-image-note').hidden = Boolean(signed || isText || file || !image.dataset.existingImageUrl);
        const [width,height] = (tag('s') || size.value).split('x').map(Number);
        display.style.width = width + 'px';
        display.style.height = height + 'px';
        fit();

        if (file !== previousFile) {
            if (local) URL.revokeObjectURL(local);
            local = file ? URL.createObjectURL(file) : null;
            previousFile = file;
        }
        const url = isText ? null : local || previewImageUrl(content?.payload || image.dataset.existingImageUrl, origins);
        const payload = isText ? content?.payload ?? text.value : url;
        const description = content?.description || input('description').value;
        const callToAction = content?.call_to_action || input('callToAction').value;
        if (url && url === lastImage && !signed) {
            for (const [selector, value] of [['description',description],['call-to-action',callToAction]]) {
                const overlay = display.querySelector('.nostr-ddspace-' + selector);
                if (overlay) {
                    overlay.textContent = value;
                    overlay.style.visibility = value ? 'visible' : 'hidden';
                }
            }
            return;
        }
        const current = ++version;
        lastImage = url;
        for (const dispose of disposers.splice(0)) dispose();
        display.replaceChildren();
        display.style.backgroundImage = '';
        status.removeAttribute('data-error');
        function fail(reason) {
            if (current !== version || !lifecycle.active) return;
            lastImage = null;
            status.dataset.error = '';
            status.textContent = reason;
        }
        if (!payload) {
            if (!isText && (signed || image.dataset.existingImageUrl)) fail('This image is unavailable on the configured Blossom servers.');
            else status.textContent = isText ? 'Write your ad text to see a preview.' : 'Choose an image to see a preview.';
            return;
        }
        const options = {noLink: true, allowedImageOrigins: origins, imageUrl: url};
        status.textContent = signed ? (url ? 'Published · ' + new URL(url).host : 'Published text') :
            local ? 'Draft · ' + file.name : url ? 'Blossom · ' + new URL(url).host : 'Draft preview';
        disposers = signed
            ? Renderer.renderEvent(display, signed, () => {}, fail, options)
            : Renderer.render(display, {mimeType, payload, description, callToAction, actionType:'interaction',
                link:safeLinkUrl(input('link').value) || 'https://example.com'}, () => {}, fail, options);
    }
    function fileChanged() {
        const mime = image.files[0]?.type;
        const supported = ['image/png','image/jpeg','image/gif'];
        image.setCustomValidity(mime && !supported.includes(mime) ? 'Choose a PNG, JPEG or GIF image.' : '');
        if (supported.includes(mime)) type.value = mime;
        render();
    }
    image.addEventListener('change', fileChanged);
    for (const el of [type, text, size, input('description'), input('callToAction')]) {
        el.addEventListener(el.tagName === 'SELECT' ? 'change' : 'input', render);
    }
    lifecycle.cleanup.push(() => {
        observer.disconnect();
        if (dialog.open) dialog.close();
        for (const dispose of disposers) dispose();
        if (local) URL.revokeObjectURL(local);
    });
    render();
    return event => {
        signed = event;
        image.value = '';
        if (type.value.startsWith('image/')) image.dataset.existingImageUrl = JSON.parse(event.content).payload;
        render();
    };
}
