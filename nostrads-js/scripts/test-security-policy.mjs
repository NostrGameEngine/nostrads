import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
const original = await readFile(new URL('../src/console/components/wallet-budget.js', import.meta.url), 'utf8');
const source = original.replace("import NostrAds from '../nostr-ads.js';", 'const NostrAds = globalThis.testNetwork;')
    .replace("import {getConfig} from './options.js';", 'const getConfig = async () => globalThis.testConfig;');
let response = {status: 'unlimited'}, calls = 0;
globalThis.testNetwork = {newConsoleNetwork() { return {async checkWalletBudget() { calls++; return response; }, close() {}}; }};
const {setupWalletBudget, campaignBudget} = await import('data:text/javascript;base64,' + Buffer.from(source).toString('base64'));
const dummy = 'nostr+walletconnect://' + '1'.repeat(64) + '?relay=wss%3A%2F%2Fexample.com&secret=' + '2'.repeat(64);
const fake = 'nostr+walletconnect://' + '3'.repeat(64) + '?relay=wss%3A%2F%2Fexample.com&secret=' + '4'.repeat(64);
function field(value = '') { return {value, hidden: false, checked: false, textContent: '', dataset: {}, addEventListener() {}}; }
async function setup(testmode, nwc) {
    globalThis.testConfig = {testmode, testmode_config: {nwc: fake}};
    const fields = {'[name="nwc"]': field(nwc), '[name="dailyBudget"]': field('100'), '[name="expire_at"]': field('2099-01-01'), '[data-field="wallet-budget-status"]': field(), '[data-field="wallet-limit-warning"]': field(), '[data-field="wallet-budget-warning-detail"]': field(), '[data-field="confirm-wallet-limit"]': field()};
    const life = {active: true, cleanup: []};
    const guard = await setupWalletBudget({querySelector: key => fields[key]}, life);
    return {fields, guard, life};
}
let total = campaignBudget('100', '2099-01-01').totalMsats;
for (const amount of [total - 1, total]) {
    response = {status: 'limited', totalMsats: amount, usedMsats: 0, period: 'never'};
    const item = await setup(false, dummy);
    await item.guard.beforePublish();
    const data={nwc:dummy,dailyBudget:100000,expire_at:Date.parse('2099-01-01')};
    item.guard.validatePublishData(data);
    for (const changed of [{nwc:fake},{dailyBudget:100001},{expire_at:data.expire_at+86400000}]) {
        assert.throws(()=>item.guard.validatePublishData({...data,...changed}),/changed/);
    }
    assert.equal(item.fields['[data-field="wallet-limit-warning"]'].hidden, true);
    item.life.cleanup.forEach(fn => fn());
}
response = {status: 'limited', totalMsats: total + 1, usedMsats: 0, period: 'never'};
let item = await setup(false, dummy);
await assert.rejects(item.guard.beforePublish(), /Confirm/);
assert.equal(item.fields['[data-field="wallet-limit-warning"]'].hidden, false);
item.fields['[data-field="confirm-wallet-limit"]'].checked = true;
await item.guard.beforePublish();
response = {status: 'unlimited'};
await assert.rejects(item.guard.beforePublish(), /Confirm/, 'a changed wallet limit must require renewed confirmation');
item.life.cleanup.forEach(fn => fn());
response = {status: 'unlimited'};
item = await setup(true, dummy);
await assert.rejects(item.guard.beforePublish(), /Confirm/);
assert.equal(item.fields['[data-field="wallet-limit-warning"]'].hidden, false);
item.life.cleanup.forEach(fn => fn());
const before = calls;
item = await setup(true, fake);
await item.guard.beforePublish();
assert.equal(calls, before);
item.life.cleanup.forEach(fn => fn());
response = {status: 'limited', totalMsats: total, usedMsats: 0, period: 'never'};
item = await setup(false, dummy);
let resolveBudget;
const previousFactory = globalThis.testNetwork.newConsoleNetwork;
globalThis.testNetwork.newConsoleNetwork = () => ({
    checkWalletBudget() { return new Promise(resolve => { resolveBudget = resolve; }); }, close() {}
});
const publishing = item.guard.beforePublish();
item.fields['[name="nwc"]'].value = fake;
resolveBudget(response);
await assert.rejects(publishing, /changed/, 'a different wallet was published using a previous wallet budget');
item.life.cleanup.forEach(fn => fn());
globalThis.testNetwork.newConsoleNetwork = previousFactory;
console.log('Wallet budget policy passed: lower/equal, higher, custom demo wallet and dedicated demo wallet.');
