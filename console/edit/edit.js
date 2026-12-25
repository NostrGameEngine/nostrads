import { getSession, createClient } from '../components/session.js?v=8c29b6a2ade158e09d4d2ed61cca78428474d10f';
import { getRelays, getBlossomEndpoints } from '../components/options.js?v=8c29b6a2ade158e09d4d2ed61cca78428474d10f';

import showError from '../components/error.js?v=8c29b6a2ade158e09d4d2ed61cca78428474d10f';
import { saveAd, deleteAd } from '../components/adstore.js?v=8c29b6a2ade158e09d4d2ed61cca78428474d10f';
import { campaignName, newCampaignId, openCreative } from '../components/campaigns.js?v=8c29b6a2ade158e09d4d2ed61cca78428474d10f';
import { setupCampaignConfirmation } from '../components/click-confirmation.js?v=8c29b6a2ade158e09d4d2ed61cca78428474d10f';
import { lookupConfirmationEndpoint } from '../components/delegates.js?v=8c29b6a2ade158e09d4d2ed61cca78428474d10f';
import { trackRelays } from './relay-progress.js?v=8c29b6a2ade158e09d4d2ed61cca78428474d10f';
import { createCreative } from './creative.js?v=8c29b6a2ade158e09d4d2ed61cca78428474d10f';

import {bidContext, paymentSettings, loadCampaigns, invalidateCampaigns, pauseCreatives,
    restoreDraft, saveDraft, retireDraft, takeCampaign} from '../components/private-campaigns.js?v=8c29b6a2ade158e09d4d2ed61cca78428474d10f';

function editorContext(params) {
    if (params.has('campaign')) return {mode:'campaign', id:params.get('campaign')};
    const modes = ['see', 'edit', 'add', 'duplicate'].filter((mode) => params.has(mode));
    if (!modes.length) return { mode: 'new', event: {}, content: {} };
    if (modes.length !== 1) throw new Error('Invalid editor mode.');
    const mode = modes[0];
    const event = JSON.parse(decodeURIComponent(params.get(mode)));
    if (event.kind !== 30100 || event.pubkey !== getSession()?.pubkey || !/^[0-9a-f]{64}$/.test(event.id)) {
        throw new Error('Open a creative from your account.');
    }
    return bidContext(event,mode,params.get('isLive') === 'true');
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
    const {event: source, live} = context;
    let mode = context.mode;
    const whole = mode === 'campaign';
    const editable = mode !== 'see';
    const canAppend = () => editable && mode !== 'edit';
    const form = view.querySelector('#adForm');
    const name = form.querySelector('#campaign-name');
    const list = form.querySelector('#creative-list');
    const errorBox = form.querySelector('#error');
    const template = form.querySelector('#creative-template');
    const summary = form.querySelector('#publish-summary');
    const progress = form.querySelector('#publication-progress');
    let delivery;
    const meter = progress.querySelector('progress');
    const phase = progress.querySelector('#publication-label');
    const counter = progress.querySelector('#publication-creative');
    progress.oncancel = event => {
        event.preventDefault();
        if (!progress.querySelector('#publication-decision').hidden) progress.querySelector('#stop-publication').click();
    };

    // Track completed steps, not elapsed time. Mining duration is unpredictable.
    function showProgress(title, totalSteps, label) {
        progress.querySelector('#publication-title').textContent = title;
        counter.textContent = '';
        meter.max = totalSteps;
        stage(label, 0);
        progress.showModal();
    }

    function stage(label, step) {
        phase.textContent = label;
        meter.value = step;
    }

    const submit = form.querySelector('#submit');
    const add = form.querySelector('#add-creative');
    const append = form.querySelector('#append-creative');
    const save = form.querySelector('#save-campaign');
    const toggle = form.querySelector('#toggle-campaign');
    const message = form.querySelector('#campaign-action-status');
    function inform(text) { message.textContent = text; message.hidden = !text; }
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
    let syncing = false;
    const syncStatus = form.querySelector('#campaign-sync');
    const retry = form.querySelector('#retry-sync');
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

    // Some browser signers accept only one pending decryption request at a time.
    let unlocks = Promise.resolve();
    function unlock(task) {
        const result = unlocks.then(() => {
            ensureCurrent();
            return task();
        });
        unlocks = result.catch(() => {});
        return result;
    }
    const confirmation = setupCampaignConfirmation(
        form, account.pubkey, event => unlock(async () => (await getClient()).getConfirmationSetup(event)), lookupConfirmationEndpoint
    );

    function ensureCurrent() {
        if (!current()) throw new Error('The active account changed.');
    }

    async function restoreCampaign() {
        const {groups, failed} = await loadCampaigns();
        if (!current()) return;
        const group = groups.find(group => group.id === context.campaign.id);
        const siblings = (group?.creatives || [])
            .filter(item => item.event && (item.live || (failed && item.status === 'local')) &&
                item.status !== 'expired' && item.event.id !== source.id)
            .map(item => item.event);
        if (mode !== 'edit' && (live || mode === 'see' || group?.creatives.some(item => item.event?.id === source.id))) {
            siblings.unshift(source);
        }
        confirmation.restore(siblings, failed);
        refresh();
    }

    function groupIdentity() {
        return campaign ?? {id:newCampaignId(), name:campaignName(name.value.trim() || cards[0].field('description').value)};
    }

    function activeCards() { return cards.filter(card => card.live && (card.published || card.replaces)); }

    function pausedCards() { return cards.filter(card => !card.published && card.stored?.data.paused); }

    // A live creative is editable immediately, but only a user edit should
    // cause a replacement. Restoring settings must not mark siblings as edited.
    function pendingEdit(card) {
        return !card.published && (!card.syncedLive || card.view.dataset.edited);
    }

    function canPause(card) {
        return card.live && (card.published || card.syncedLive);
    }

    function refresh() {
        let totalMsats = 0;
        const remaining = cards.filter(pendingEdit).length;
        cards.forEach((card, index) => {
            const value = key => card.field(key).value;
            const size = value('size').replace('x', '×');
            const title = value('description').trim();
            const daily = Number(value('dailyBudget'));
            if (!whole || pendingEdit(card)) totalMsats += Math.round(daily * 1000);
            card.order = index;
            card.view.querySelector('.creative-title').textContent =
                `Creative ${index + 1}` + (title ? ' · ' + title : '');
            card.view.querySelector('.creative-info').textContent =
                [value('mimeType').startsWith('text/') ? 'Text' : 'Image', size,
                    daily ? daily + ' sats/day' : ''].filter(Boolean).join(' · ');
            card.remove.hidden = !canAppend() || card.published || Boolean(card.replaces) || (cards.length < 2 && !card.stored);
            const state = card.view.querySelector('.creative-state');
            const control = card.view.querySelector('.toggle-creative');
            const edit = card.view.querySelector('.edit-creative');
            edit.hidden = !editable || !card.published;
            control.hidden = !editable || !(canPause(card) || !card.published && card.stored && !card.replaces);
            control.textContent = canPause(card) ? 'Pause' : card.stored?.data.paused ? 'Resume' : 'Start';
            if (card.syncedLive && !card.published && !card.stored) {
                state.hidden = false;
                state.textContent = pendingEdit(card) ? 'Unsaved changes' : 'Active';
            } else if (!card.published && card.stored) {
                state.hidden = false;
                state.dataset.state = card.stored.data.paused ? 'paused' : 'draft';
                state.textContent = card.replaces ? 'Draft changes to live ad' : card.stored.data.paused ? 'Paused' : 'Draft';
            }
        });
        form.querySelector('#creative-count').textContent = cards.length;
        const count = cards.length;
        const bid = cards[0]?.field('bid').value || '0';
        const total = (totalMsats / 1000).toLocaleString('en-US', {maximumFractionDigits: 3});
        summary.textContent = count > 1 ? `${count} creatives · Combined daily budget ${total} sats`
            : `Bid ${bid} ${Number(bid) === 1 ? "sat" : "sats"} per interaction` + (editable ? ` · Daily budget ${total} sats` : '');
        if (editable && remaining < count && !whole) {
            summary.textContent = `${count - remaining} of ${count} published · ` + summary.textContent;
        }
        if (whole && remaining === 0) summary.textContent = count + (count === 1 ? ' creative' : ' creatives');
        else if (whole) summary.textContent = remaining + (remaining === 1 ? ' creative' : ' creatives') + ' to publish · ' + total + ' sats/day';
        submit.hidden = !editable || remaining === 0;
        save.hidden = submit.hidden;
        const running = activeCards().length;
        const paused = pausedCards().length;
        const fullCampaign = whole || mode === 'new' && campaign && !remaining;
        toggle.hidden = !fullCampaign || !(running || paused);
        toggle.textContent = running ? 'Pause campaign' : 'Resume campaign';
        submit.textContent = mode === 'edit' ? (live ? 'Publish replacement' : 'Republish creative')
            : paused && remaining === paused ? 'Save and resume'
            : remaining < count && !whole ? 'Publish remaining'
            : campaign && count === 1 && !whole ? 'Publish creative' : 'Save and publish';
        add.hidden = mode === 'edit';
        append.hidden = !canAppend();
        confirmation.refresh(cards.filter(card => !card.published));
        updateActions();
    }

    function setBusy(value) {
        busy = value;
        list.inert = value;
        name.disabled = value || Boolean(campaign);
        updateActions();
    }

    function updateActions() {
        const blocked = busy || syncing;
        const restoring = cards.some(card => card.unlocking && pendingEdit(card));
        submit.disabled = save.disabled = blocked || restoring;
        add.disabled = append.disabled = blocked;
        toggle.disabled = blocked || (restoring && !activeCards().length);
        for (const card of cards) {
            card.duplicate.disabled = blocked || Boolean(card.unlocking);
            card.view.querySelector('.toggle-creative').disabled = blocked || Boolean(card.unlocking && !canPause(card));
            card.view.querySelector('[data-field="retry-settings"]').disabled = busy;
        }
    }

    async function saveOnly() {
        if (!current() || save.disabled || busy || syncing) return;
        setBusy(true);
        showError(view, null);
        const group = groupIdentity();
        try {
            const drafts = cards.filter(pendingEdit);
            showProgress('Save campaign', drafts.length, 'Preparing encrypted draft…');
            const ads = await getClient();
            for (const [index, card] of drafts.entries()) {
                ensureCurrent();
                counter.textContent = `Creative ${index + 1} of ${drafts.length}`;
                stage('Saving encrypted draft…', index);
                await saveDraft(ads, group, card);
                meter.value = index + 1;
                campaign = group;
                name.value = group.name;
                card.syncedLive = false;
                delete card.view.dataset.edited;
            }
            if (current()) inform('Saved privately on your relays. Live ads are unchanged.');
        } catch (error) {
            inform('');
            if (current()) showError(view, error);
        } finally {
            progress.close();
            if (current()) { setBusy(false); refresh(); }
        }
    }

    async function pause(selected) {
        if (busy || syncing || !current() || !selected.length) return;
        showError(view, null);
        if (cards.some(card => pendingEdit(card) && card.replaces)) {
            showError(view, 'Finish editing the live creative before pausing this campaign.');
            return;
        }
        if (cards.some(card => pendingEdit(card) && (!card.stored || card.view.dataset.edited))) {
            showError(view, 'Save your changes before pausing.');
            return;
        }
        if (!confirm(`Pause ${selected.length} active creative(s)? An encrypted copy will be saved before withdrawal.`)) return;
        setBusy(true);
        try {
            inform('Saving private copies and withdrawing active ads…');
            const targets = selected.map(card => ({
                event:card.publishedEvent || card.source, status:'published', stored:card.stored
            }));
            try {
                await pauseCreatives(await getClient(), targets, ensureCurrent);
            } finally {
                selected.forEach((card, index) => { card.stored = targets[index].stored; });
            }
            if (current()) location.hash = 'campaigns';
        } catch (error) {
            inform('');
            if (current()) showError(view, 'Pause incomplete. Refresh your campaigns before retrying. ' + error.message);
        } finally { if (current()) setBusy(false); }
    }

    async function keepOriginal(card) {
        if (card.published) return openCreative(card.publishedEvent, 'duplicate');
        setBusy(true);
        try {
            card.keepOriginal();
            card.live = false;
            // Keep the edits in place. Reloading must also open a copy, never a replacement.
            const params = new URLSearchParams({duplicate: encodeURIComponent(JSON.stringify(source))});
            history.replaceState(history.state, '', '#edit?' + params);
            mode = 'duplicate';
            if (live) confirmation.include(source);
            card.duplicate.textContent = 'Duplicate creative';
            const note = card.view.querySelector('[data-field="duplicate-note"]');
            note.textContent = 'Publishing this copy will leave the original creative unchanged. Check the wallet connection before publishing.';
            note.hidden = false;
            refresh();
        } finally {
            if (current()) setBusy(false);
        }
    }

    async function mountCard(props, replace = null, previous = null) {
        const card = createCreative(template, sequence++);
        props.deferSettings = props.mode === 'edit' || props.mode === 'resume';
        try {
            await card.initialize(props, taxonomy, previous);
            ensureCurrent();
        } catch (error) {
            card.dispose();
            throw error;
        }
        card.live = props.live && !['duplicate','add'].includes(props.mode) &&
            Number((props.source || props.event).tags?.find(tag => tag[0] === 'expiration')?.[1] || Infinity) > Date.now()/1000;
        card.view.querySelector('.edit-creative').onclick = () => addCard(card, true);
        card.view.querySelector('.toggle-creative').onclick = () => canPause(card) ? pause([card]) : publish(null,[card]);
        card.duplicate.addEventListener('click', () => {
            if (!current() || busy) return;
            if (!editable) return openCreative(source, 'duplicate');
            if (mode === 'edit') return keepOriginal(card);
            addCard(card);
        });
        if (mode === 'edit') card.duplicate.textContent = 'Save as a new creative';
        card.remove.addEventListener('click', async () => {
            if (busy || card.published || card.replaces) return;
            if ((card.stored || card.view.dataset.edited) && !confirm('Remove this draft creative?')) return;
            setBusy(true);
            try {
                if (card.stored) await retireDraft(await getClient(), card.stored);
                ensureCurrent();
                form.querySelector('#confirmation-setup').after(errorBox);
                cards.splice(cards.indexOf(card), 1);
                card.dispose();
                card.view.remove();
                showError(view, null);
                if (!cards.length) { location.hash = 'campaigns'; return; }
                if (cards.length === 1) cards[0].view.open = true;
                refresh();
            } catch (error) { if (current()) showError(view,error); }
            finally { if (current()) setBusy(false); }
        });
        const edited = event => {
            // Searching in a Choices input or acknowledging a wallet notice is not an edit.
            if (card.published || !event.target.matches('input[name]:not(.choices__input), textarea[name], select[name]')) return;
            card.changedFields?.add(event.target.name);
            card.view.dataset.edited = 'true';
            inform('');
            refresh();
        };
        card.view.addEventListener('input', edited);
        card.view.addEventListener('change', edited);
        card.view.addEventListener('nostrads:delegate-selection', () => {
            if (current() && cards.includes(card)) confirmation.refresh();
        });
        if (replace) {
            cards[cards.indexOf(replace)] = card;
            replace.view.replaceWith(card.view);
            confirmation.exclude(replace.publishedEvent.id);
            replace.dispose();
        } else {
            cards.push(card);
            list.append(card.view);
        }
        if (props.deferSettings) restoreSettings(card);
        return card;
    }

    async function addCard(original, replace = false) {
        if (!current() || busy || syncing || !canAppend()) return;
        setBusy(true);
        try {
            let props = {mode:'new',event:{},content:{}};
            if (original?.published) {
                props = bidContext(original.publishedEvent,replace ? 'edit' : 'duplicate',replace && original.live);
                if (!replace) Object.assign(props, await unlock(async () => paymentSettings(await getClient(), original.publishedEvent)));
            } else if (original) {
                props = {mode:'duplicate', event:{}, content:{}, draft:original.snapshot()};
            }
            const card = await mountCard(props, replace ? original : null, original ? null : cards.at(-1));
            refresh();
            for (const other of cards) other.view.open = other === card;
            focusCard(card);
        } catch (error) { if (current()) showError(view,error); }
        finally { if (current()) setBusy(false); }
    }

    function focusCard(card) {
        card.view.open = true;
        card.view.scrollIntoView({block: 'start'});
    }

    async function publish(event, selectedCards) {
        event?.preventDefault();
        if (!editable || !current() || busy || syncing || submit.disabled || submit.hidden) return;
        const ready = cards.filter(card => pendingEdit(card) && !card.stored?.data.paused);
        const drafts = selectedCards || (ready.length ? ready : pausedCards());
        if (!drafts.length) return;
        showError(view, null);
        inform('');
        const invalid = drafts.map(card => card.view.querySelector(':invalid')).find(Boolean);
        if (invalid) {
            for (let parent = invalid.closest('details'); parent; parent = parent.parentElement.closest('details')) parent.open = true;
            invalid.reportValidity();
            return;
        }
        if (drafts.some(card => card.stored?.data.paused) && !confirm(
            'Resume these creatives? Their current spending limits still apply.'
        )) return;
        setBusy(true);
        let selected;
        try {
            const steps = 5;
            showProgress('Publish campaign', 1 + steps * drafts.length, 'Checking wallet and campaign settings…');
            const ads = await getClient();
            for (const card of drafts) {
                selected = card;
                await card.validate();
                ensureCurrent();
            }
            const group = groupIdentity();
            let allowPartial = false;
            for (const [index, card] of drafts.entries()) {
                ensureCurrent();
                selected = card;
                const base = 1 + index * steps;
                counter.textContent = `Creative ${index + 1} of ${drafts.length}`;
                stage('Preparing creative…', base);
                const data = await card.prepare(ads, label => stage(label, base));
                ensureCurrent();
                stage('Saving encrypted draft…', base + 1);
                await saveDraft(ads,group,card,data.mimeType.startsWith('image/') ? data.payload : null);
                ensureCurrent();
                campaign = group;
                name.value = group.name;
                stage('Calculating proof of work…', base + 2);
                const prior = card.replaces || card.stored.data.paused;
                if (prior) {
                    const delay = (prior.created_at + 1) * 1000 - Date.now();
                    if (delay > 5000) throw new Error('Check your clock before replacing this creative.');
                    if (delay > 0) await new Promise(resolve => setTimeout(resolve,delay));
                    ensureCurrent();
                }
                delivery = trackRelays(progress, allowPartial, (label, fraction) => stage(label, base + 4 + fraction));
                const signed = await ads.publish(
                    {...data,adId:card.stored.data.adId,campaignId:group.id,campaignName:group.name},
                    (attempts, done) => {
                        if (!current()) return;
                        if (done) stage('Signing creative…', base + 3);
                        else stage('Proof of work · ' + attempts.toLocaleString() + ' attempts', base + 2);
                    },
                    delivery.report
                );
                ensureCurrent();
                const previous = card.replaces;
                const wasLive = card.live;
                const record = card.stored;
                card.savedFile = null;
                card.live = true;
                card.syncedLive = false;
                confirmation.publish(card.markPublished(signed), previous?.id);
                invalidateCampaigns();
                await saveAd(signed);
                ensureCurrent();
                if (previous) {
                    // Withdraw the superseded revision on relays that missed the replacement.
                    if (wasLive) await ads.cancel(previous.id);
                    await deleteAd(previous.id);
                }
                if (record?.data.paused) await deleteAd(record.data.paused.id);
                await retireDraft(ads, record);
                card.stored = null;
                const decision = await delivery.wait();
                delivery.close();
                delivery = null;
                ensureCurrent();
                if (decision === 'stop') {
                    inform(index + 1 < drafts.length ? 'Publication stopped. Remaining creatives were not published.'
                        : 'This creative is live on the relays that confirmed.');
                    return;
                }
                if (decision === 'continue') allowPartial = true;
            }
            if (!current()) return;
            if (drafts.some(card => card.confirmation.enabled)) {
                for (const card of cards) card.view.open = false;
                refresh();
                confirmation.show();
            } else if (!cards.some(pendingEdit)) location.hash = 'campaigns';
            else inform('Creative published. Your other drafts are unchanged.');
        } catch (error) {
            if (!current()) return;
            const prefix = selected && cards.length > 1 ? `Creative ${cards.indexOf(selected) + 1} · ` : '';
            showError(view, prefix + (selected?.published ? 'Published, but cleanup is incomplete. Refresh before retrying. ' : '') +
                (error.message || String(error)));
            if (selected) {
                selected.view.querySelector('summary').after(errorBox);
                focusCard(selected);
            }
        } finally {
            delivery?.close();
            delivery = null;
            progress.close();
            if (current()) { setBusy(false); refresh(); }
        }
    }

    function setupActions() {
        form.addEventListener('submit', publish);
        save.onclick = saveOnly;
        toggle.onclick = () => activeCards().length ? pause(activeCards()) : publish(null, pausedCards());
        add.addEventListener('click', () => editable ? addCard() : openCreative(source, 'add'));
        append.addEventListener('click', () => addCard());
        if (campaign) name.value = campaign.name;
        if (editable) return;
        const clone = form.querySelector('#clone');
        clone.hidden = false;
        clone.addEventListener('click', () => openCreative(source, 'edit', live));
        const stop = form.querySelector('#cancel');
        stop.hidden = !live;
        stop.textContent = 'Pause creative';
        stop.onclick = () => pause([cards[0]]);
        const remove = form.querySelector('#delete');
        remove.hidden = live;
        remove.addEventListener('click', async () => {
            if (!current() || !confirm("Remove this device's saved copy? This does not delete the creative from relays.")) return;
            await deleteAd(source.id);
            invalidateCampaigns();
            if (current()) location.hash = 'campaigns';
        });
    }

    setupActions();
    function restoreSettings(card) {
        const note = card.view.querySelector('[data-field="duplicate-note"]');
        const retrySettings = card.view.querySelector('[data-field="retry-settings"]');
        note.hidden = false;
        note.textContent = 'Restoring the wallet and daily budget…';
        retrySettings.hidden = true;
        retrySettings.onclick = () => {
            if (!current() || busy || card.unlocking || card.published) return;
            restoreSettings(card);
            updateActions();
        };
        // A retry also respects fields entered after the original request failed.
        card.changedFields ??= new Set();
        card.unlocking = unlock(async () => paymentSettings(await getClient(), card.source)).then(({settings}) => {
            if (!current() || !cards.includes(card) || card.published) return;
            const wallet = card.field('nwc');
            const daily = card.field('dailyBudget');
            if (settings) {
                if (!card.changedFields.has('dailyBudget')) {
                    daily.value = String(settings.dailyMsats / 1000);
                    daily.dispatchEvent(new Event('input'));
                }
                if (!card.changedFields.has('nwc') && !card.changedFields.has('delegate')) {
                    wallet.value = settings.nwc;
                    wallet.dispatchEvent(new Event('input'));
                }
            }
            card.confirmation.restore(settings);
            const missing = !settings || (card.confirmation.enabled && card.confirmation.info().failed);
            retrySettings.hidden = !missing;
            note.hidden = !missing && Boolean(wallet.value && daily.value);
            note.textContent = missing ? 'Could not unlock all private settings. Retry or enter the missing details.'
                : 'Enter the wallet and daily budget for this creative.';
            if (!missing) card.changedFields = null;
        }).catch(error => {
            if (current()) {
                card.confirmation.restore(null);
                retrySettings.hidden = false;
                note.textContent = 'Could not unlock private settings.';
                showError(view, error);
            }
        }).finally(() => {
            card.unlocking = null;
            if (current()) refresh();
        });
    }

    function checking() {
        syncing = true;
        retry.hidden = true;
        delete form.dataset.conflict;
        syncStatus.hidden = false;
        syncStatus.textContent = 'Checking for newer versions. You can edit while we check.';
        setBusy(busy);
    }

    async function reconcile(snapshot, pending) {
        const result = await pending;
        if (!current()) return;
        const updated = result?.groups.find(group => group.id === snapshot.id);
        const items = new Map(updated?.creatives.map(item => [item.event?.id, item]));
        const changed = updated?.creatives.length !== snapshot.creatives.length ||
            snapshot.creatives.some(({event}) => !items.has(event.id) || items.get(event.id).stored);
        if (!result || result.failed || changed) {
            // A retry preserves the form. Replacing it with a different signed
            // revision or an existing draft requires an explicit reload.
            const conflict = result && !result.failed && changed;
            form.dataset.conflict = 'true';
            syncStatus.textContent = conflict
                ? 'A creative or draft changed. Reload the latest campaign before publishing.'
                : 'Could not check the relays. Retry without losing your edits.';
            retry.textContent = conflict ? 'Reload campaign' : 'Retry';
            retry.hidden = false;
            retry.onclick = () => {
                if (!current()) return;
                if (conflict) {
                    if (confirm('Reload this campaign and discard unsaved changes?')) location.reload();
                    return;
                }
                checking();
                reconcile(snapshot, loadCampaigns({refresh:true}).catch(() => null));
            };
            return;
        }
        // Keep the mounted inputs intact, only update the live revision flags.
        for (const card of cards) {
            const item = items.get(card.source.id);
            card.live = item.live && (!item.expiry || item.expiry > Date.now()/1000);
            card.syncedLive = item.status === 'published' && Boolean(card.replaces);
        }
        syncing = false;
        syncStatus.hidden = true;
        // These are verified public revisions with no draft attached. Saving
        // uses a new record ID, never overwriting an unreadable draft.
        if (result.privateFailed) inform('Some private drafts could not be opened. You can still edit the published creatives.');
        setBusy(busy);
        refresh();
    }

    async function openGroup() {
        const action = takeCampaign(context.id);
        const request = action?.revisions ? action : null;
        const pending = loadCampaigns().catch(() => null);
        const snapshot = action?.snapshot;
        if (snapshot) checking();
        const result = snapshot ? {groups:[snapshot]} : await pending;
        if (!result) throw new Error('Could not load this campaign. Check your signer and relays.');
        const {groups,failed,privateFailed} = result;
        ensureCurrent();
        const group = groups.find(group => group.id === context.id);
        if (!group) throw new Error('Campaign not found. Check your account and relay settings.');
        campaign = {id:group.id,name:group.name};
        name.value = group.name;
        const focus = params.get('focus');
        const focused = item => focus && (item.event?.id === focus || item.stored?.key === focus);
        const ordered = group.creatives.slice().sort((a,b) => Number(focused(b)) - Number(focused(a)));
        const start = [];
        for (const item of ordered) {
            const props = item.stored && (!item.live || item.edited)
                ? await restoreDraft(await getClient(),item) : bidContext(item.event,'edit',item.live);
            if (item.edited) Object.assign(props,{replaces:item.event,live:true,source:item.event});
            if (item.stored) props.stored = item.stored;
            const card = await mountCard(props);
            card.syncedLive = props.mode === 'edit' && item.status === 'published';
            card.savedFile = props.draft?.file;
            card.view.open = cards.length === 1;
            if (item.status === 'upgrade') {
                const state = card.view.querySelector('.creative-state');
                state.textContent = 'Previous format · review and republish';
                state.hidden = false;
                card.view.dataset.edited = 'true';
            }
            if (!card.published && !item.edited && request?.revisions.has(item.stored?.event.id)) start.push(card);
        }
        confirmation.restore([],failed);
        if (snapshot) reconcile(snapshot, pending);
        if (ordered.some(item => item.status === 'upgrade')) inform('These creatives need a new signature and proof of work. Review the settings, save and publish, then replace any old website code.');
        if (failed) inform('Some campaign data could not be refreshed. Check your relays and signer.');
        else if (privateFailed) inform('Some private drafts could not be opened. You can still edit the published creatives.');
        if (request && (failed || privateFailed || start.length !== request.revisions.size)) {
            inform('The saved selection changed or could not be verified. Review the campaign before publishing.');
            return [];
        }
        return start;
    }

    loadTaxonomy().then(async data => {
        if (!current()) return;
        taxonomy = data;
        let start;
        if (whole) start = await openGroup();
        else {
            if (mode === 'duplicate') Object.assign(context,await paymentSettings(await getClient(),source));
            if (context.campaign) confirmation.loading();
            await mountCard(context);
        }
        ensureCurrent();
        setBusy(false);
        refresh();
        loading.remove();
        form.hidden = false;
        if (context.campaign) await restoreCampaign();
        if (params.get('focus') === 'tracking') confirmation.show();
        if (start?.length) {
            // The editor stays usable while a paused creative unlocks. Only
            // resume the exact drafts selected in the dashboard, untouched.
            const revisions = start.map(card => card.stored.event.id);
            await Promise.all(cards.filter(pendingEdit).map(card => card.unlocking));
            if (!current() || busy || cards.some(card => card.view.dataset.edited)) return;
            if (start.some((card, i) => !cards.includes(card) || card.stored?.event.id !== revisions[i])) return;
            await publish(null,start);
        }
    }).catch(error => {
        if (current()) {
            const message = error.message || 'Could not open this campaign. Refresh the page and try again.';
            if (form.hidden) loading.textContent = message;
            else showError(view,message);
        }
    });
    return () => {
        active = false;
        progress.close();
        delivery?.close();
        client?.close();
        confirmation.dispose();
        for (const card of cards) card.dispose();
    };
}
