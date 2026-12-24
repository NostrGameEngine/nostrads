import Renderer, { safeLinkUrl, safeImageUrl } from '../ad-render.js';
import { defaultDelegate, getConfig, getImageOrigins, previewImageUrl } from '../components/options.js';
import { setupDelegates } from '../components/delegates.js?v=7';
import { setupEndDate, setupWalletBudget } from '../components/wallet-budget.js?v=5';
import { setupClickConfirmation } from '../components/click-confirmation.js?v=7';

// The field name stays the same on every bid. IDs, labels and descriptions are local to each card.
function bindFields(view, index) {
    const prefix = index === 0 ? '' : `creative-${index}-`;
    const ids = new Map();
    for (const element of view.querySelectorAll('[data-field], [name]')) {
        const field = element.dataset.field;
        element.id = prefix + (field || 'field-' + element.name);
        if (field) ids.set(field, element.id);
        if (element.name) ids.set(element.name, element.id);
    }
    for (const label of view.querySelectorAll('label[for]')) {
        label.htmlFor = ids.get(label.htmlFor);
    }
    for (const element of view.querySelectorAll('[aria-describedby]')) {
        element.setAttribute('aria-describedby', ids.get(element.getAttribute('aria-describedby')));
    }
}

function getInputs(view) {
    return view.querySelectorAll('input[name], select[name], textarea[name]');
}

async function getData(view, ads) {
    const inputEls = getInputs(view);
    const data = {};
    for (const inputEl of inputEls) {
        if (!ads && !['mimeType', 'payload', 'size', 'link', 'callToAction'].includes(inputEl.name)) continue;
        if (!inputEl.name || (inputEl.disabled && ads) || inputEl.style.display === 'none') continue;
        if (inputEl.type === 'file' && inputEl.files.length > 0) {
            const file = inputEl.files[0];
            if (file.type.startsWith('image/')) {
                if (!ads) {
                    data[inputEl.name] = URL.createObjectURL(file);
                } else {
                    const imgData = new Uint8Array(await file.arrayBuffer());
                    const descriptor = await ads.uploadImage({
                        imageData: imgData,
                        mimeType: file.type,
                    });

                    data[inputEl.name] = descriptor.url;
                }
            } else {
                console.warn(`File ${file.name} is not an image, skipping.`);
            }
            continue;
        } else if (inputEl.type === 'file') {
            data[inputEl.name] = inputEl.dataset.existingImageUrl || null;
            continue;
        } else if (inputEl.type === 'checkbox') {
            data[inputEl.name] = inputEl.checked;
        } else if (inputEl.type === 'radio') {
            if (inputEl.checked) {
                data[inputEl.name] = inputEl.value;
            }
        } else if (inputEl.tagName.toLowerCase() === 'select' && inputEl.multiple) {
            data[inputEl.name] = Array.from(inputEl.selectedOptions).map((option) => option.value);
        } else {
            if (inputEl.type === 'date') {
                const date = new Date(inputEl.value);
                if (!isNaN(date.getTime())) {
                    data[inputEl.name] = date.getTime();
                }
            } else {
                data[inputEl.name] = inputEl.value;
            }
        }

        const cnvTo = inputEl.getAttribute('cnvTo');
        if (cnvTo === 'array') {
            data[inputEl.name] = data[inputEl.name]
                .split('\n')
                .map((s) => s.trim())
                .filter((s) => s.length > 0);
        } else if (cnvTo === 'sats') {
            const raw = parseFloat(data[inputEl.name]) * 1000; // Convert to millisatoshis
            const value = ['maxRoutingFeeMsats', 'dailyBudget'].includes(inputEl.name) ? Math.round(raw) : raw;
            data[inputEl.name] = value;
        }

        if ((!data[inputEl.name] && !(inputEl.name === 'maxRoutingFeeMsats' && data[inputEl.name] === 0)) || (Array.isArray(data[inputEl.name]) && data[inputEl.name].length === 0)) {
            data[inputEl.name] = null;
        }
    }

    data.actionType = 'click';
    data.maxPayouts = 3; // per offerer
    data.payoutResetInterval = 3600; // in seconds

    return data;
}

async function loadProps(view, { event, content, mode }, lifecycle) {
    const tags = event.tags || [];
    const mimeType = tags.find((tag) => tag[0] === 'm')?.[1];
    const inputEls = getInputs(view);
    for (const el of inputEls) {
        const name = el.getAttribute('name');
        if (!name || name === 'nwc' || name === 'dailyBudget' || (mode === 'add' && name === 'payload')) continue;
        const aliases =
            el
                .getAttribute('alias')
                ?.split(',')
                .map((s) => s.trim()) || [];

        const set = async v => {
            try {
                if (el.type === 'file') {
                    if (!mimeType?.startsWith('image/')) return;
                    const safeUrl = safeImageUrl(v, await getImageOrigins());
                    if (!safeUrl)
                        throw new Error('This image host is not in your selected Blossom servers or configured CDNs.');
                    el.dataset.existingImageUrl = safeUrl;
                    el.required = false;
                } else if (el.type === 'checkbox') {
                    el.checked = v;
                } else if (el.type === 'radio') {
                    if (el.value === v) {
                        el.checked = true;
                    }
                } else if (el.type === 'date') {
                    if (!isNaN(v)) {
                        el.value = new Date(v * 1000).toISOString().split('T')[0];
                    }
                } else if (el.tagName.toLowerCase() === 'select' && el.multiple) {
                    for (const option of el.options) {
                        if (Array.isArray(v) ? v.includes(option.value) : v === option.value) option.selected = true;
                    }
                } else {
                    const cnvTo = el.getAttribute('cnvTo');
                    if (cnvTo === 'sats') {
                        v = parseFloat(v) / 1000; // Convert from millisatoshis to satoshis
                    }

                    if (cnvTo === 'array') {
                        el.value = [el.value, v].filter(Boolean).join('\n');
                    } else {
                        el.value = v;
                    }
                }
            } catch (e) {
                console.error(`Error setting value for ${name} (${aliases.join(', ')}):`, e);
            }
        };

        for (const [k, v] of Object.entries(content)) {
            if (k === name || aliases.includes(k)) {
                await set(v);
                break;
            }
        }

        for (const tag of tags) {
            if (tag[0] === name || aliases.includes(tag[0])) {
                await set(tag[1]);
            }
        }
    }

    const config = await getConfig();
    if (!lifecycle.active) return;
    const delegateInput = view.querySelector('input[name="delegate"]');
    if (!delegateInput.value) delegateInput.value = defaultDelegate(config) || '';
    if (config.testmode && mode !== 'see') {
        const nwcInput = view.querySelector('[data-field="nwc"]');
        const nwcInfo = view.querySelector('[data-field="nwcInfo"]');
        nwcInput.defaultValue = config.testmode_config?.nwc || '';
        nwcInfo.textContent = nwcInput.value
            ? 'Demo console · A test wallet connection is prefilled.'
            : 'Demo console · Use a test wallet for this campaign.';
        nwcInfo.hidden = false;
    }
    const dailyBudgetInput = view.querySelector('input[name="dailyBudget"]');
    if (mode === 'new') dailyBudgetInput.value = '1000';
    else dailyBudgetInput.placeholder = mode === 'see' ? 'Private' : 'Set a daily limit';
}

// Copy only editable campaign data. Do not copy authorization, acknowledgements,
// generated snippets or object URLs owned by the source card.
function copyDraft(source, target) {
    for (const input of getInputs(target)) {
        if (input.name === 'nwc') continue;
        const original = source.querySelector(input.dataset.field
            ? `[data-field="${input.dataset.field}"]` : `[name="${input.name}"]`);
        if (input.type === 'file') {
            if (original.files.length) {
                input.files = original.files;
                if (original.validity.customError) input.setCustomValidity(original.validationMessage);
            }
            if (original.dataset.existingImageUrl) input.dataset.existingImageUrl = original.dataset.existingImageUrl;
        } else if (input.type === 'checkbox') {
            input.checked = original.checked;
        } else if (input.multiple) {
            const selected = new Set(Array.from(original.selectedOptions, option => option.value));
            for (const option of input.options) option.selected = selected.has(option.value);
        } else {
            input.value = original.value;
        }
    }
}

function setupChoices(select, name, lifecycle) {
    const choices = new Choices(select, {
        removeItemButton: true,
        searchEnabled: true,
        searchPlaceholderValue: `Search ${name}...`,
        placeholderValue: `Select ${name}`,
        classNames: { containerOuter: ['choices', 'choices--purple'] },
    });
    lifecycle.cleanup.push(() => choices.destroy());
    return choices;
}

function setupPreview(view, lifecycle) {
    const dialog = view.querySelector('dialog');
    const container = view.querySelector('[data-field="previewContainer"]');
    const previewEl = view.querySelector('[data-field="preview"]');
    view.querySelector('[data-field="open-preview"]').addEventListener('click', () => dialog.showModal());
    dialog.querySelector('button').addEventListener('click', () => dialog.close());
    lifecycle.cleanup.push(() => { if (dialog.open) dialog.close(); });
    const mimeTypeEl = view.querySelector('select[name="mimeType"]');
    const payloadTextEl = view.querySelector('[data-field="payloadText"]');
    const payloadImageEl = view.querySelector('[data-field="payloadImage"]');
    payloadImageEl.accept = 'image/png,image/jpeg,image/gif';
    payloadImageEl.addEventListener('change', () => {
        const type = payloadImageEl.files[0]?.type;
        const supported = ['image/png', 'image/jpeg', 'image/gif'];
        payloadImageEl.setCustomValidity(type && !supported.includes(type) ? 'Choose a PNG, JPEG or GIF image.' : '');
        if (supported.includes(type)) {
            mimeTypeEl.value = type;
            mimeTypeEl.dispatchEvent(new Event('change'));
        }
    });
    mimeTypeEl.addEventListener('change', (e) => {
        const isText = e.target.value.startsWith('text/');
        payloadTextEl.style.display = isText ? 'block' : 'none';
        payloadTextEl.disabled = !isText;
        payloadImageEl.style.display = isText ? 'none' : 'block';
        payloadImageEl.disabled = isText;
        payloadImageEl.required = !isText && !payloadImageEl.dataset.existingImageUrl;
        view.querySelector('[data-field="creative-label"]').htmlFor = isText ? payloadTextEl.id : payloadImageEl.id;
        view.querySelector('[data-field="existing-image-note"]').hidden =
            isText || !payloadImageEl.dataset.existingImageUrl || payloadImageEl.files.length > 0;
    });
    mimeTypeEl.dispatchEvent(new Event('change'));

    let previewDisposers = [];
    let localImageUrl = null;
    let previewVersion = 0;
    function fit() {
        if (!dialog.open || !lifecycle.active) return;
        const width = parseFloat(previewEl.style.width);
        const height = parseFloat(previewEl.style.height);
        if (!(width > 0 && height > 0)) return;
        const scale = Math.min(2, container.clientWidth / width, (window.innerHeight - 180) / height);
        previewEl.style.transform = `scale(${scale})`;
        previewEl.style.left = `${Math.max(0, (container.clientWidth - width * scale) / 2)}px`;
        container.style.height = `${height * scale}px`;
    }
    const resizeObserver = new ResizeObserver(fit);
    resizeObserver.observe(container);
    lifecycle.cleanup.push(() => resizeObserver.disconnect());
    lifecycle.cleanup.push(() => {
        previewDisposers.forEach((dispose) => dispose());
        if (localImageUrl) URL.revokeObjectURL(localImageUrl);
    });
    const update = async () => {
        const version = ++previewVersion;
        const data = await getData(view, null);
        const imageOrigins = await getImageOrigins();
        if (!lifecycle.active || version !== previewVersion) {
            if (data.payload?.startsWith('blob:')) URL.revokeObjectURL(data.payload);
            return;
        }
        previewDisposers.forEach((dispose) => dispose());
        previewDisposers = [];
        if (localImageUrl) URL.revokeObjectURL(localImageUrl);
        localImageUrl = data.payload?.startsWith('blob:') ? data.payload : null;
        if (data.mimeType?.startsWith('image/') && data.payload && !localImageUrl) {
            data.payload = previewImageUrl(data.payload, imageOrigins);
        }
        if (data.payload) {
            previewDisposers = Renderer.render(
                previewEl,
                { ...data, link: safeLinkUrl(data.link) || 'https://example.com' },
                () => {},
                () => {},
                { noLink: true, allowedImageOrigins: imageOrigins }
            );
        } else {
            previewEl.textContent = 'Add an image or write your ad text to see a preview.';
            previewEl.style.backgroundImage = '';
        }
        const size = data.size.split('x').map((s) => parseInt(s, 10));
        previewEl.style.width = `${size[0]}px`;
        previewEl.style.height = `${size[1]}px`;

        fit();
    };
    for (const input of view.querySelectorAll('[name="mimeType"], [name="payload"], [name="size"], [name="link"], [name="callToAction"]')) {
        input.addEventListener('input', update);
        input.addEventListener('change', update);
    }
    update();
}

export function createCreative(template, index) {
    const view = template.content.firstElementChild.cloneNode(true);
    bindFields(view, index);
    const lifecycle = {active: true, cleanup: []};
    const field = name => view.querySelector(`[name="${name}"]`);
    const remove = view.querySelector('.remove-creative');
    const duplicate = view.querySelector('.duplicate-creative');
    const maximum = view.querySelector('[data-field="max-expiry"]');
    const choices = [];
    let wallet;
    let confirmation;
    let published = null;

    function lock() {
        for (const input of getInputs(view)) input.disabled = true;
        for (const select of choices) select.disable();
        for (const button of view.querySelectorAll('.delegate-select')) button.disabled = true;
        remove.hidden = true;
        maximum.hidden = true;
    }

    return {
        view, field, remove, duplicate,
        get published() { return Boolean(published); },
        get publishedEvent() { return published; },
        get confirmation() { return confirmation; },
        async initialize(context, taxonomy, previous) {
            for (const {id, label} of taxonomy.categories) field('category').add(new Option(label, id));
            for (const [code, name] of Object.entries(taxonomy.languages)) {
                field('languages').add(new Option(`${code.toUpperCase()} - ${name}`, code));
            }
            const editable = context.mode !== 'see';
            await loadProps(view, context, lifecycle);
            if (!lifecycle.active) return;
            if (previous) field('delegate').value = previous.field('delegate').value;
            if (context.mode === 'duplicate') {
                const note = view.querySelector('[data-field="duplicate-note"]');
                if (context.draft) {
                    copyDraft(context.draft, view);
                } else if (context.dailyMsats) {
                    field('dailyBudget').value = String(context.dailyMsats / 1000);
                }
                note.hidden = false;
                note.textContent = field('dailyBudget').value
                    ? 'This copy has its own budget. Check the wallet connection before publishing.'
                    : 'Set a daily budget and check the wallet connection for this copy.';
            }
            setupEndDate(view);
            const delegates = await setupDelegates(view, lifecycle);
            if (!lifecycle.active) return;
            confirmation = setupClickConfirmation(view, lifecycle, delegates, editable ? null : context.event);
            wallet = await setupWalletBudget(view, lifecycle);
            if (!lifecycle.active) return;
            choices.push(setupChoices(field('category'), 'categories', lifecycle));
            choices.push(setupChoices(field('languages'), 'languages', lifecycle));
            setupPreview(view, lifecycle);
            if (!editable) lock();
        },
        async validate() {
            if (!safeLinkUrl(field('link').value)) throw new Error('Use an HTTPS landing page.');
            confirmation.validate();
            await wallet.beforePublish();
        },
        async prepare(client) {
            const data = await getData(view, client);
            wallet.validatePublishData(data);
            confirmation.prepare(data);
            return data;
        },
        markPublished(event) {
            published = event;
            lock();
            field('nwc').value = '';
            field('nwc').dispatchEvent(new Event('input'));
            view.querySelector('[data-field="nwcInfo"]').hidden = true;
            view.querySelector('.creative-state').hidden = false;
            return confirmation.published(event);
        },
        dispose() {
            lifecycle.active = false;
            lifecycle.cleanup.splice(0).forEach(dispose => dispose());
            view.querySelectorAll('input[type="password"]').forEach(input => { input.value = ''; });
        },
    };
}
