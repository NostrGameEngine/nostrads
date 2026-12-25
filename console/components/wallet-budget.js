import NostrAds from '../nostr-ads.js?v=ce63cfeb3e6754879a9f554290c39896906be3f3';
import {getConfig} from './options.js?v=ce63cfeb3e6754879a9f554290c39896906be3f3';

const day = 86400000;
// NIP-AD measures lifetime in days, including leap days.
const maxDays = 3650;

export function setupEndDate(view) {
    const input = view.querySelector('[name="expire_at"]');
    const hint = view.querySelector('[data-field="expiry-hint"]');
    const button = view.querySelector('[data-field="max-expiry"]');
    function updateBounds() {
        const now = Date.now();
        const date = days => new Date(now + days * day).toISOString().slice(0, 10);
        input.min = date(1);
        input.max = date(maxDays);
        hint.textContent = `Stops at 00:00 UTC. Latest date: ${input.max} (3,650 days).`;
        input.setCustomValidity(input.validity.rangeOverflow ? `Choose an end date on or before ${input.max}.`
            : input.validity.rangeUnderflow ? `Choose an end date on or after ${input.min}.` : '');
    }
    input.addEventListener('focus', updateBounds);
    input.addEventListener('input', updateBounds);
    button.addEventListener('click', () => {
        updateBounds();
        input.value = input.max;
        input.dispatchEvent(new Event('input', {bubbles: true}));
    });
    updateBounds();
}

const sats = msats => new Intl.NumberFormat('en-US', {maximumFractionDigits: 3}).format(msats / 1000);

export function campaignBudget(dailySats, endDate, now = Date.now()) {
    const dailyMsats = Math.round(Number(dailySats) * 1000);
    const end = Date.parse(endDate);
    if (!Number.isSafeInteger(dailyMsats) || dailyMsats <= 0 || !Number.isFinite(end) || end <= now) return null;
    // Date inputs use UTC midnight, matching the campaign expiration sent by the editor.
    const days = Math.ceil((end - now) / day);
    if (days > maxDays) return null;
    const totalMsats = dailyMsats * days;
    return Number.isSafeInteger(totalMsats) ? {dailyMsats, days, totalMsats, end} : null;
}

export async function setupWalletBudget(view, lifecycle) {
    const config = await getConfig();
    if (!lifecycle.active) return {beforePublish() { throw new Error('The campaign editor has closed.'); }};
    const input = view.querySelector('[name="nwc"]');
    const daily = view.querySelector('[name="dailyBudget"]');
    const endDate = view.querySelector('[name="expire_at"]');
    const status = view.querySelector('[data-field="wallet-budget-status"]');
    const warning = view.querySelector('[data-field="wallet-limit-warning"]');
    const detail = view.querySelector('[data-field="wallet-budget-warning-detail"]');
    const confirm = view.querySelector('[data-field="confirm-wallet-limit"]');
    const isDemoWallet = () => config.testmode === true && Boolean(config.testmode_config?.nwc)
        && input.value.trim() === config.testmode_config.nwc.trim();
    let version = 0;
    let network;
    let timer;
    let budget;
    let checkedConnection;
    let state = 'empty';
    let confirmationPolicy;
    let confirmationBudget;
    let publishBudget;

    function expected() { return campaignBudget(daily.value, endDate.value); }
    function render() {
        warning.hidden = true;
        status.textContent = '';
        delete status.dataset.state;
        if (isDemoWallet() || !input.value.trim()) { state = 'empty'; return; }
        const target = expected();
        const policy = JSON.stringify([input.value, daily.value, endDate.value, target?.days]);
        if (policy !== confirmationPolicy) { confirm.checked = false; confirmationPolicy = policy; }
        if (!budget) { state = 'checking'; status.textContent = 'Checking the wallet’s spending limit…'; return; }
        const recurring = budget.period && budget.period !== 'never';
        const allowance = recurring ? budget.totalMsats : Math.max(0, budget.totalMsats - budget.usedMsats);
        const budgetPolicy = JSON.stringify([budget.status, budget.period, allowance]);
        if (budgetPolicy !== confirmationBudget) { confirm.checked = false; confirmationBudget = budgetPolicy; }
        const summary = target
            ? `Creative budget: ${sats(target.dailyMsats)} sats × ${target.days} day${target.days === 1 ? '' : 's'} = ${sats(target.totalMsats)} sats.`
            : 'Choose a daily budget and a future end date to compare the wallet limit.';
        if (budget.status !== 'limited') {
            state = 'unverified';
            warning.hidden = false;
            status.textContent = target ? summary : '';
            detail.textContent = budget.status === 'unlimited'
                ? 'The wallet reports that this connection has no spending limit.'
                : budget.status === 'invalid'
                    ? 'Enter a valid Nostr Wallet Connect URL to check its spending limit.'
                    : 'This wallet’s spending limit could not be verified. Its get_budget method may be unavailable or not permitted for this connection.';
            if (budget.status === 'invalid') state = 'invalid';
            return;
        }
        if (!target) { state = 'missing-dates'; status.textContent = summary; return; }
        // A recurring limit resets in full. A one-time limit can only spend what remains.
        const limit = recurring ? `${budget.period} wallet limit` : 'remaining wallet allowance';
        if (allowance > target.totalMsats) {
            state = 'unverified';
            warning.hidden = false;
            status.textContent = summary;
            detail.textContent = `Your ${limit} is ${sats(allowance)} sats, more than this creative’s budget. Reduce the limit in your wallet to restrict your exposure.`;
            return;
        }
        state = 'matched';
        status.dataset.state = 'success';
        status.textContent = `${summary} Your ${limit} is ${sats(allowance)} sats.`;
    }
    function validConnection(connection) {
        try {
            const uri = new URL(connection);
            const relays = uri.searchParams.getAll('relay');
            return uri.protocol === 'nostr+walletconnect:' && /^[0-9a-f]{64}$/i.test(uri.hostname)
                && /^[0-9a-f]{64}$/i.test(uri.searchParams.get('secret') ?? '') && relays.length > 0 && relays.length <= 5;
        } catch (_) { return false; }
    }
    async function check() {
        clearTimeout(timer);
        const attempt = ++version;
        network?.close();
        network = null;
        checkedConnection = input.value.trim();
        if (isDemoWallet() || !input.value.trim()) { budget = null; render(); return; }
        if (!validConnection(input.value.trim())) { budget = {status: 'invalid'}; render(); return; }
        budget = null;
        render();
        const probe = NostrAds.newConsoleNetwork();
        network = probe;
        try {
            const result = await probe.checkWalletBudget(input.value.trim());
            if (!lifecycle.active || attempt !== version) return;
            budget = result;
            render();
        } catch (_) {
            if (!lifecycle.active || attempt !== version) return;
            budget = {status: 'unknown'};
            render();
        } finally {
            probe.close();
            if (network === probe) network = null;
        }
    }
    function connectionChanged() {
        version++;
        clearTimeout(timer);
        network?.close();
        network = null;
        budget = null;
        checkedConnection = undefined;
        confirmationPolicy = undefined;
        confirmationBudget = undefined;
        confirm.checked = false;
        render();
        if (!isDemoWallet() && input.value.trim()) timer = setTimeout(check, 500);
    }
    input.addEventListener('input', connectionChanged);
    input.addEventListener('change', () => {
        if (checkedConnection !== input.value.trim()) check();
    });
    for (const field of [daily, endDate]) field.addEventListener('input', render);
    lifecycle.cleanup.push(() => { version++; clearTimeout(timer); network?.close(); });
    if (input.value.trim() && !isDemoWallet()) check();
    else render();
    return {
        async beforePublish() {
            publishBudget = null;
            const policy = JSON.stringify([input.value.trim(), daily.value, endDate.value]);
            if (!isDemoWallet()) await check();
            if (!lifecycle.active || policy !== JSON.stringify([input.value.trim(), daily.value, endDate.value])) {
                throw new Error('The wallet or campaign budget changed. Review it and publish again.');
            }
            if (state === 'invalid') throw new Error('Enter a valid Nostr Wallet Connect URL.');
            if (!expected()) throw new Error('Choose a daily budget and an end date within the next 3,650 days.');
            if (!isDemoWallet() && state !== 'matched' && !confirm.checked) {
                throw new Error('Confirm that this NWC connection has a spending limit in your wallet.');
            }
            publishBudget = {connection: input.value.trim(), dailyMsats: expected().dailyMsats, end: expected().end};
        },
        validatePublishData(data) {
            if (!publishBudget || data.nwc.trim() !== publishBudget.connection
                || data.dailyBudget !== publishBudget.dailyMsats || data.expire_at !== publishBudget.end) {
                throw new Error('The wallet or campaign budget changed. Review it and publish again.');
            }
        }
    };
}
