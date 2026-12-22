import { getSession, createClient } from '../components/session.js';
import { getRelays, getBlossomEndpoints } from '../components/options.js';

import showError from '../components/error.js';
import { saveAd, deleteAd } from '../components/adstore.js';
import { campaignIdentity, campaignName, newCampaignId, openCreative } from '../components/campaigns.js';
import { createCreative } from './creative.js';

function editorContext(params) {
    const modes = ['see', 'edit', 'add'].filter((mode) => params.has(mode));
    if (!modes.length) return { mode: 'new', event: {}, content: {} };
    if (modes.length !== 1) throw new Error('Invalid editor mode.');
    const mode = modes[0];
    const event = JSON.parse(decodeURIComponent(params.get(mode)));
    if (event.kind !== 30100 || event.pubkey !== getSession()?.pubkey || !/^[0-9a-f]{64}$/.test(event.id)) {
        throw new Error('Open a creative from your account.');
    }
    const content = JSON.parse(event.content);
    const campaign = campaignIdentity(event, content.description);
    if (content.click_confirmation && mode !== 'see') {
        const target = new URL(content.link);
        target.searchParams.delete('nostrads_offer');
        target.searchParams.delete('nostrads_creative');
        content.link = target.href;
    }
    return { mode, event, content, campaign, live: params.get('isLive') === 'true' };
}

async function loadTaxonomy() {
    async function read(file) {
        const response = await fetch(new URL('../data/' + file + '.json', import.meta.url));
        if (!response.ok) throw new Error('Could not load ad categories and languages.');
        return response.json();
    }
    const [categories, languages] = await Promise.all([read('categories'), read('languages')]);
    return { categories, languages };
}

export function mountEditor(view, params = new URLSearchParams()) {
    const account = getSession();
    if (!account) throw new Error('Log in to create a campaign.');
    const context = editorContext(params);
    const {mode, event: source, live} = context;
    const editable = mode !== 'see';
    const canAppend = mode === 'new' || mode === 'add';
    const form = view.querySelector('#adForm');
    const name = form.querySelector('#campaign-name');
    const list = form.querySelector('#creative-list');
    const errorBox = form.querySelector('#error');
    const template = form.querySelector('#creative-template');
    const summary = form.querySelector('#publish-summary');
    const submit = form.querySelector('#submit');
    const add = form.querySelector('#add-creative');
    const append = form.querySelector('#append-creative');
    const loading = document.createElement('p');
    loading.setAttribute('role', 'status');
    loading.textContent = 'Loading campaign editor…';
    form.hidden = true;
    view.prepend(loading);

    const cards = [];
    let taxonomy;
    let campaign = context.campaign;
    let sequence = 0;
    let active = true;
    let busy = false;
    let client;
    const current = () => active && getSession() === account;
    async function getClient() {
        if (!client) {
            const [relays, endpoints] = await Promise.all([getRelays(), getBlossomEndpoints()]);
            if (!current()) throw new Error('The campaign editor has closed.');
            client ??= createClient(relays, endpoints);
        }
        return client;
    }

    function refresh() {
        let totalMsats = 0;
        const remaining = cards.filter(card => !card.published).length;
        cards.forEach((card, index) => {
            const value = key => card.field(key).value;
            const size = value('size').replace('x', '×');
            const title = value('description').trim();
            const daily = Number(value('dailyBudget'));
            totalMsats += Math.round(daily * 1000);
            card.view.querySelector('.creative-title').textContent =
                `Creative ${index + 1}` + (title ? ' · ' + title : '');
            card.view.querySelector('.creative-info').textContent =
                [value('mimeType').startsWith('text/') ? 'Text' : 'Image', size,
                    daily ? daily + ' sats/day' : ''].filter(Boolean).join(' · ');
            card.remove.hidden = !canAppend || card.published || cards.length < 2;
        });
        form.querySelector('#creative-count').textContent = cards.length;
        const count = cards.length;
        const bid = cards[0]?.field('bid').value || '0';
        const total = (totalMsats / 1000).toLocaleString('en-US', {maximumFractionDigits: 3});
        summary.textContent = count > 1 ? `${count} creatives · Combined daily budget ${total} sats`
            : `Bid ${bid} ${Number(bid) === 1 ? "sat" : "sats"} per click` + (editable ? ` · Daily budget ${total} sats` : '');
        if (editable && remaining < count) {
            summary.textContent = `${count - remaining} of ${count} published · ` + summary.textContent;
        }
        submit.hidden = !editable || remaining === 0;
        submit.textContent = mode === 'edit' ? (live ? 'Publish replacement' : 'Republish creative')
            : remaining < count ? 'Publish remaining' : mode === 'add' && count === 1 ? 'Publish creative' : 'Publish campaign';
        add.hidden = mode === 'edit';
        append.hidden = !canAppend;
    }

    function setBusy(value) {
        busy = value;
        list.inert = value;
        name.disabled = value || Boolean(campaign);
        for (const button of [add, append, submit]) button.disabled = value;
    }

    async function addCard(initial = false) {
        if (!current() || busy) return;
        if (!initial && !canAppend) return;
        setBusy(true);
        const card = createCreative(template, sequence++);
        const previous = cards.at(-1);
        try {
            await card.initialize(initial ? context : {mode: 'new', event: {}, content: {}},
                taxonomy, previous, async event => (await getClient()).getConfirmationSetup(event));
            if (!current()) {
                card.dispose();
                return;
            }
            card.remove.addEventListener('click', () => {
                if (busy || card.published || cards.length < 2) return;
                if (card.view.dataset.edited && !confirm('Remove this draft creative?')) return;
                list.after(errorBox);
                cards.splice(cards.indexOf(card), 1);
                card.dispose();
                card.view.remove();
                showError(view, null);
                refresh();
                if (cards.length === 1) cards[0].view.open = true;
            });
            card.view.addEventListener('input', () => {
                card.view.dataset.edited = 'true';
                refresh();
            });
            card.view.addEventListener('change', refresh);
            cards.push(card);
            list.append(card.view);
            refresh();
            if (!initial) {
                for (const other of cards) other.view.open = other === card;
                card.view.scrollIntoView({block: 'start'});
            }
        } catch (error) {
            card.dispose();
            if (initial) throw error;
            if (current()) showError(view, error);
        } finally {
            if (current()) setBusy(false);
        }
    }

    function focusCard(card) {
        card.view.open = true;
        card.view.scrollIntoView({block: 'start'});
    }

    async function publish(event) {
        event.preventDefault();
        if (!editable || !current() || busy || submit.hidden) return;
        const drafts = cards.filter(card => !card.published);
        if (!drafts.length) return;
        showError(view, null);
        const invalid = form.querySelector(':invalid');
        if (invalid) {
            for (let parent = invalid.closest('details'); parent; parent = parent.parentElement.closest('details')) {
                parent.open = true;
            }
            invalid.reportValidity();
            return;
        }
        setBusy(true);
        let selected;
        try {
            // Validate every draft before asking the signer to publish the first one.
            for (const card of drafts) {
                selected = card;
                await card.validate();
                if (!current()) return;
            }
            const group = campaign ?? {
                id: newCampaignId(),
                name: campaignName(name.value.trim() || cards[0].field('description').value),
            };
            const ads = await getClient();
            for (const card of drafts) {
                if (!current()) return;
                selected = card;
                submit.textContent = 'Publishing ' + (cards.indexOf(card) + 1) + ' of ' + cards.length + '…';
                const data = await card.prepare(ads);
                if (!current()) return;
                const signed = await ads.publish({...data, campaignId: group.id, campaignName: group.name});
                if (!current()) return;

                // Each relay publication is independent. A retry must skip accepted bids.
                campaign = group;
                name.value = group.name;
                card.markPublished(signed);
                await saveAd(signed);
                if (!current()) return;
                if (mode === 'edit') {
                    if (live) await ads.cancel(source.id);
                    await deleteAd(source.id);
                }
            }
            if (!current()) return;
            const setup = cards.find(card => card.needsSetup);
            if (setup) {
                for (const card of cards) card.view.open = card.needsSetup;
                setup.showSetup();
            } else location.hash = 'campaigns';
        } catch (error) {
            if (!current()) return;
            const prefix = selected && cards.length > 1 ? `Creative ${cards.indexOf(selected) + 1} · ` : '';
            showError(view, prefix + (error.message || String(error)));
            if (selected) {
                selected.view.querySelector('summary').after(errorBox);
                focusCard(selected);
            }
        } finally {
            if (current()) {
                setBusy(false);
                refresh();
            }
        }
    }

    function setupActions() {
        form.addEventListener('submit', publish);
        add.addEventListener('click', () => editable ? addCard() : openCreative(source, 'add'));
        append.addEventListener('click', () => addCard());
        if (campaign) name.value = campaign.name;
        if (editable) return;
        const clone = form.querySelector('#clone');
        clone.hidden = false;
        clone.addEventListener('click', () => openCreative(source, 'edit', live));
        const stop = form.querySelector('#cancel');
        stop.hidden = !live;
        stop.addEventListener('click', async () => {
            if (!current() || !confirm('Stop this creative? Other creatives in the campaign will keep running.')) return;
            try {
                await (await getClient()).cancel(source.id);
                if (!current()) return;
                await saveAd(source);
                if (current()) location.hash = 'campaigns';
            } catch (error) {
                if (current()) showError(view, error);
            }
        });
        const remove = form.querySelector('#delete');
        remove.hidden = live;
        remove.addEventListener('click', async () => {
            if (!current() || !confirm("Remove this device's saved copy? This does not delete the creative from relays.")) return;
            await deleteAd(source.id);
            if (current()) location.hash = 'campaigns';
        });
    }

    setupActions();
    loadTaxonomy().then(async data => {
        if (!current()) return;
        taxonomy = data;
        await addCard(true);
        if (!current()) return;
        loading.remove();
        form.hidden = false;
    }).catch(() => {
        if (current()) loading.textContent = 'Could not open this campaign. Refresh the page and try again.';
    });
    return () => {
        active = false;
        client?.close();
        for (const card of cards) card.dispose();
    };
}
