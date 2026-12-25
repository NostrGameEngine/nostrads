import {safeLinkUrl, safeImageUrl} from '../ad-render.js?v=8c29b6a2ade158e09d4d2ed61cca78428474d10f';
import {checkDelivery, setupPreview} from './preview.js?v=8c29b6a2ade158e09d4d2ed61cca78428474d10f';
import { defaultDelegate, getConfig, getImageOrigins } from '../components/options.js?v=8c29b6a2ade158e09d4d2ed61cca78428474d10f';
import { setupDelegates } from '../components/delegates.js?v=8c29b6a2ade158e09d4d2ed61cca78428474d10f';
import { setupEndDate, setupWalletBudget } from '../components/wallet-budget.js?v=8c29b6a2ade158e09d4d2ed61cca78428474d10f';
import { setupClickConfirmation } from '../components/click-confirmation.js?v=8c29b6a2ade158e09d4d2ed61cca78428474d10f';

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

function selectedValues(select) {
    return Array.from(select.options).filter(option => option.selected).map(option => option.value);
}

function snapshot(view) {
    const values = {};
    for (const input of getInputs(view)) {
        if (input.disabled && input.type !== 'checkbox') continue;
        if (input.type === 'file') values.payload = input.dataset.existingImageUrl || '';
        else if (input.type === 'checkbox') values[input.name] = input.checked;
        else if (input.multiple) values[input.name] = selectedValues(input);
        else values[input.name] = input.value;
    }
    const image = view.querySelector('[data-field="payloadImage"]');
    return {values, file: image.disabled ? null : image.files[0]};
}

function applyDraft(view, {values, file}) {
    for (const input of getInputs(view)) {
        const value = values[input.name];
        if (value == null) continue;
        if (input.type === 'file') {
            if (file) {
                const transfer = new DataTransfer();
                transfer.items.add(file);
                input.files = transfer.files;
            } else if (values.mimeType.startsWith('image/') && value) input.dataset.existingImageUrl = value;
        } else if (input.type === 'checkbox') input.checked = value === true;
        else if (input.multiple) {
            for (const option of input.options) option.selected = value.includes(option.value);
        } else if (input.name !== 'payload' || values.mimeType === 'text/plain') input.value = value;
    }
}

async function getData(view, client, report) {
    const {values, file} = snapshot(view);
    const data = {...values, actionType: 'interaction', maxPayouts: 3, payoutResetInterval: 3600};
    for (const input of getInputs(view)) {
        if (input.disabled) continue;
        const key = input.name;
        const value = data[key];
        if (input.type === 'date') data[key] = Date.parse(value);
        if (input.getAttribute('cnvTo') === 'sats') data[key] = Math.round(Number(value) * 1000);
        if (input.getAttribute('cnvTo') === 'array') data[key] = value.split('\n').map(s => s.trim()).filter(Boolean);
        if (data[key] === '' || (Array.isArray(data[key]) && !data[key].length)) data[key] = null;
    }
    if (data.mimeType.startsWith('image/')) {
        if (file) {
            report('Uploading image to Blossom…');
            const descriptor = await client.uploadImage({imageData: new Uint8Array(await file.arrayBuffer()), mimeType:file.type});
            data.payload = descriptor?.url;
            data.mimeType = file.type;
        }
        report('Checking image availability…');
        await checkDelivery(data.payload, file);
    }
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
                if (name === 'payload' && el.type !== 'file' && mimeType?.startsWith('image/')) return;
                if (el.type === 'file') {
                    if (!mimeType?.startsWith('image/')) return;
                    const safeUrl = safeImageUrl(v, await getImageOrigins());
                    if (!safeUrl) return;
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

function setupChoices(select, name, lifecycle) {
    // Choices reads the selected attribute when it builds a multi-select.
    for (const option of select.options) option.defaultSelected = option.selected;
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

export function createCreative(template, index) {
    const view = template.content.firstElementChild.cloneNode(true);
    bindFields(view, index);
    const lifecycle = {active: true, cleanup: []};
    const field = name => view.querySelector(`[name="${name}"]`);
    const remove = view.querySelector('.remove-creative');
    const duplicate = view.querySelector('.duplicate-creative');
    const maximum = view.querySelector('[data-field="max-expiry"]');
    const choices = [];
    let showSigned;
    let source;
    let replaces;
    let stored;
    let delegates;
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
        get source() { return source; },
        get replaces() { return replaces; },
        keepOriginal() { replaces = null; confirmation.duplicate(); stored = null; },
        get stored() { return stored; },
        set stored(value) { stored = value; },
        snapshot() { return snapshot(view); },
        get published() { return Boolean(published); },
        get publishedEvent() { return published; },
        get confirmation() { return confirmation; },
        async initialize(context, taxonomy, previous) {
            for (const {id, label} of taxonomy.categories) field('category').add(new Option(label, id));
            for (const [code, name] of Object.entries(taxonomy.languages)) {
                field('languages').add(new Option(`${code.toUpperCase()} - ${name}`, code));
            }
            const editable = context.mode !== 'see';
            stored = context.stored;
            replaces = context.replaces || (context.mode === 'edit' ? context.event : null);
            source = context.source || (context.event.id ? context.event : null);
            if (!editable) published = source;
            await loadProps(view, context, lifecycle);
            if (!lifecycle.active) return;
            if (previous) field('delegate').value = previous.field('delegate').value;
            if (context.draft) applyDraft(view, context.draft);
            if (context.mode === 'duplicate' && context.event.tags) {
                for (const el of getInputs(view)) {
                    if (el.name === 'delegate') el.value = context.event.tags.find(t => t[0] === 'D')?.[1] || el.value;
                }
            }
            if (context.settings) {
                field('dailyBudget').value = String(context.settings.dailyMsats / 1000);
                field('nwc').value = context.settings.nwc;
            }
            if (context.paymentError || context.deferSettings) {
                field('nwc').value = '';
                view.querySelector('[data-field="nwcInfo"]').hidden = true;
            }
            if (context.mode === 'duplicate' || context.paymentError) {
                const note = view.querySelector('[data-field="duplicate-note"]');
                note.hidden = false;
                note.textContent = context.paymentError
                    ? 'Could not unlock the original wallet. Enter the wallet and daily budget for this creative.'
                    : 'This copy spends independently. Check the shared wallet limit before publishing.';
            }
            if (context.draft || context.settings) {
                const config = await getConfig();
                if (field('nwc').value !== config.testmode_config?.nwc) view.querySelector('[data-field="nwcInfo"]').hidden = true;
            }
            setupEndDate(view);
            delegates = await setupDelegates(view, lifecycle);
            if (!lifecycle.active) return;
            confirmation = setupClickConfirmation(view, lifecycle, delegates, context);
            wallet = await setupWalletBudget(view, lifecycle);
            if (!lifecycle.active) return;
            choices.push(setupChoices(field('category'), 'categories', lifecycle));
            choices.push(setupChoices(field('languages'), 'languages', lifecycle));
            showSigned = setupPreview(view, lifecycle, await getImageOrigins(), published);
            if (published) {
                const state = view.querySelector('.creative-state');
                state.textContent = context.live ? 'Active' : 'Saved';
                state.hidden = false;
            }
            if (!editable) lock();
        },
        async validate() {
            if (!safeLinkUrl(field('link').value)) throw new Error('Use an HTTPS landing page.');
            await delegates.ready();
            confirmation.validate();
            await wallet.beforePublish();
        },
        async prepare(client, report) {
            const data = await getData(view, client, report);
            wallet.validatePublishData(data);
            confirmation.prepare(data);
            const bits = delegates.getSelectedProfile()?.['nostrads:bid_difficulty'] ?? 16;
            if (!Number.isInteger(bits) || bits < 1 || bits > 22) {
                throw new Error('Unsupported proof of work. Choose a different delegate.');
            }
            data.bidDifficulty = bits;
            data.conversionDays = confirmation.enabled ? Number(field('conversionDays').value) : 7;
            return data;
        },
        markPublished(event) {
            published = event;
            source = event;
            showSigned(event);
            lock();
            view.querySelector('[data-field="retry-settings"]').hidden = true;
            view.querySelector('[data-field="duplicate-note"]').hidden = true;
            field('nwc').value = '';
            field('nwc').dispatchEvent(new Event('input'));
            view.querySelector('[data-field="nwcInfo"]').hidden = true;
            const state = view.querySelector('.creative-state');
            state.hidden = false;
            state.textContent = 'Active';
            delete state.dataset.state;
            return confirmation.published(event);
        },
        dispose() {
            lifecycle.active = false;
            lifecycle.cleanup.splice(0).forEach(dispose => dispose());
            view.querySelectorAll('input[type="password"]').forEach(input => { input.value = ''; });
        },
    };
}
