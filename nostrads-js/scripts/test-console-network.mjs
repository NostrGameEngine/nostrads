import assert from 'node:assert/strict';
import {createHash, createCipheriv, createDecipheriv, randomBytes, createHmac, timingSafeEqual} from 'node:crypto';
import {readFile, mkdir} from 'node:fs/promises';
import {secp256k1, schnorr} from '../../nostrads-bindings4js/node_modules/@noble/curves/esm/secp256k1.js';
import {chacha20} from '../../nostrads-bindings4js/node_modules/@noble/ciphers/esm/chacha.js';
import {signEvent, verifyEvent} from '../../nostrads-bindings4js/scripts/sync-demo.mjs';
import {browserRuntime} from './browser-runtime.mjs';
const key = n => Buffer.from(n.toString(16).padStart(64, '0'), 'hex');
const walletKey = key(3), clientKey = key(4), advertiserKey = key(5);
const hex = bytes => Buffer.from(bytes).toString('hex');
const walletPubkey = hex(schnorr.getPublicKey(walletKey));
const clientPubkey = hex(schnorr.getPublicKey(clientKey));
const connection = `nostr+walletconnect://${walletPubkey}?relay=wss%3A%2F%2Fwallet.example&secret=${hex(clientKey)}`;
const shared = secp256k1.getSharedSecret(walletKey, '02' + clientPubkey).slice(1);
const mac = (key, ...values) => createHmac('sha256', key).update(Buffer.concat(values)).digest();
function keys(nonce, material = shared) {
    const conversation = mac(Buffer.from('nip44-v2'), Buffer.from(material));
    let previous = Buffer.alloc(0);
    const blocks = [];
    for (let n = 1; n <= 3; n++) { previous = mac(conversation, previous, nonce, Buffer.from([n])); blocks.push(previous); }
    const bytes = Buffer.concat(blocks);
    return [bytes.subarray(0, 32), bytes.subarray(32, 44), bytes.subarray(44, 76)];
}
function encrypt(text, mode) {
    if (mode === 'nip04') {
        const iv = randomBytes(16), cipher = createCipheriv('aes-256-cbc', shared, iv);
        return Buffer.concat([cipher.update(text), cipher.final()]).toString('base64') + '?iv=' + iv.toString('base64');
    }
    const bytes = Buffer.from(text), power = 2 ** Math.ceil(Math.log2(bytes.length)), chunk = power <= 256 ? 32 : power / 8;
    const padded = Buffer.alloc(2 + (bytes.length <= 32 ? 32 : chunk * Math.ceil(bytes.length / chunk)));
    padded.writeUInt16BE(bytes.length); bytes.copy(padded, 2);
    const nonce = randomBytes(32), [streamKey, streamNonce, hmacKey] = keys(nonce);
    const ciphertext = Buffer.from(chacha20(streamKey, streamNonce, padded));
    return Buffer.concat([Buffer.from([2]), nonce, ciphertext, mac(hmacKey, nonce, ciphertext)]).toString('base64');
}
function decrypt(content, mode, material = shared) {
    if (mode === 'nip04') {
        const [ciphertext, iv] = content.split('?iv='), cipher = createDecipheriv('aes-256-cbc', material, Buffer.from(iv, 'base64'));
        return Buffer.concat([cipher.update(Buffer.from(ciphertext, 'base64')), cipher.final()]).toString();
    }
    const bytes = Buffer.from(content, 'base64'), nonce = bytes.subarray(1, 33), ciphertext = bytes.subarray(33, -32);
    const [streamKey, streamNonce, hmacKey] = keys(nonce, material);
    assert(timingSafeEqual(bytes.subarray(-32), mac(hmacKey, nonce, ciphertext)));
    const padded = Buffer.from(chacha20(streamKey, streamNonce, ciphertext));
    return padded.subarray(2, 2 + padded.readUInt16BE()).toString();
}
const config = JSON.parse(await readFile(new URL('../src/console/config.json', import.meta.url)));
const runtime = await browserRuntime();
let mode = 'nip44_v2', supported = true, budget = {total_budget: 100000, used_budget: 12000, renewal_period: 'never'};
const methods = [], published = [], campaigns = [];
const cancelled = new Set();
const withdrawals = new Map();
let staleBids = false;
let bidGate;
const privateEvents = new Map();
let rejectPrivate = false;
const now = Math.floor(Date.now() / 1000);
const profile = (privateKey, createdAt, tags, content) => signEvent({kind:0, created_at:createdAt, tags, content:JSON.stringify(content)}, privateKey);
const delegate = profile(walletKey, now, [['t','nip-ad:delegate']], {
    name:'Public delegate', about:'A public provider', verified:true, 'nostrads:fees':'1000:0.01:10000',
    'nostrads:bid_difficulty': 8, 'nostrads:interaction_confirmation': {url:'https://delegate.example/confirm'}
});
const older = profile(walletKey, now - 10, [['t','nip-ad:delegate']], {name:'Outdated delegate'});
const unmarked = profile(advertiserKey, now, [['t','nip-ad:advertiser']], {name:'Advertiser'});
const malformed = signEvent({kind:0, created_at:now, tags:[['t','nip-ad:delegate']], content:'broken JSON'}, key(6));
let discoveryQueries = 0;
let additionalDelegates = [];
try {
    const context = await runtime.browser.newContext();
    const silentWrites = [];
    const delayedBids = [];
    let holdFirstAck = false;
    let confirmFirst;
    let offline = true;
    let retriedWrites = 0;
    let silentReads = false;
    await context.routeWebSocket(/.*/, socket => {
        if (socket.url().startsWith('wss://offline.example')) {
            if (offline) socket.close();
            else socket.onMessage(raw => {
                const [type, event] = JSON.parse(String(raw));
                if (type === 'EVENT') {
                    retriedWrites++;
                    socket.send(JSON.stringify(['OK',event.id,true,'']));
                }
            });
            return;
        }
        if (socket.url().startsWith('wss://silent.example')) {
            socket.onMessage(raw => {
                const [type, value] = JSON.parse(String(raw));
                if (type === 'EVENT') {
                    silentWrites.push(value.kind);
                    if (value.kind === 30100) delayedBids.push(accepted => {
                        socket.send(JSON.stringify(['OK',value.id,accepted,accepted ? '' : 'restricted: test failure']));
                    });
                }
                if (type === 'REQ' && !silentReads) socket.send(JSON.stringify(['EOSE',value]));
            });
            return;
        }
        const subscriptions = new Map(), pending = new Map();
        const flush = () => {
            for (const [requestId, event] of pending) for (const [id, filter] of subscriptions) {
                if (!filter.kinds?.includes(23195) || !filter['#e']?.includes(requestId)) continue;
                socket.send(JSON.stringify(['EVENT',id,{...event,sig:'0'.repeat(128)}]));
                const wrongCorrelation = signEvent({...event, tags:[['p',clientPubkey],['e','f'.repeat(64)]]},walletKey);
                socket.send(JSON.stringify(['EVENT',id,wrongCorrelation]));
                socket.send(JSON.stringify(['EVENT',id,event]));
                pending.delete(requestId);
            }
        };
        socket.onMessage(async message => {
            const [type, value, filter] = JSON.parse(String(message));
            if (type === 'REQ') {
                subscriptions.set(value, filter);
                if (filter.kinds?.includes(13194)) {
                    const info = signEvent({kind:13194,created_at:Math.floor(Date.now()/1000),tags:[['encryption',mode]],content:supported?'get_budget get_info':'get_info'},walletKey);
                    socket.send(JSON.stringify(['EVENT',value,info]));
                } else if (filter.kinds?.includes(0) && filter['#t']?.includes('nip-ad:delegate')) {
                    discoveryQueries++;
                    for (const event of [{...delegate,sig:'0'.repeat(128)}, delegate, older, unmarked, malformed, ...additionalDelegates]) {
                        socket.send(JSON.stringify(['EVENT',value,event]));
                    }
                } else if (filter.kinds?.includes(0) && filter.authors?.includes(walletPubkey)) {
                    socket.send(JSON.stringify(['EVENT',value,older]));
                    socket.send(JSON.stringify(['EVENT',value,delegate]));
                } else if (filter.kinds?.includes(0) && filter.authors) {
                    for (const event of additionalDelegates) {
                        if (filter.authors.includes(event.pubkey)) socket.send(JSON.stringify(['EVENT',value,event]));
                    }
                } else if (filter.kinds?.includes(5)) {
                    for (const event of withdrawals.values()) {
                        if (filter.authors?.includes(event.pubkey)) socket.send(JSON.stringify(['EVENT',value,event]));
                    }
                } else if (filter.kinds?.includes(30078)) {
                    for (const event of privateEvents.values()) {
                        if (filter.authors?.includes(event.pubkey) && filter['#t'].includes(event.tags.find(row=>row[0]==='t')[1]) &&
                            (!filter['#d'] || filter['#d'].includes(event.tags[0][1]))) socket.send(JSON.stringify(['EVENT',value,event]));
                    }
                } else if (filter.kinds?.includes(30100)) {
                    if (bidGate) await bidGate;
                    for (const event of campaigns) {
                        if ((staleBids || !cancelled.has(event.id)) && filter.authors?.includes(event.pubkey)) {
                            socket.send(JSON.stringify(['EVENT',value,event]));
                        }
                    }
                }
                socket.send(JSON.stringify(['EOSE',value]));
                flush();
            } else if (type === 'CLOSE') subscriptions.delete(value);
            else if (type === 'EVENT') {
                assert(verifyEvent(value));
                published.push(value.kind);
                if (value.kind === 30078 && rejectPrivate) {
                    socket.send(JSON.stringify(['OK',value.id,false,'restricted: test failure']));
                    return;
                }
                if (value.kind === 30078) privateEvents.set(value.tags.find(tag=>tag[0]==='d')[1],value);
                if (value.kind === 5) {
                    withdrawals.set(value.id,value);
                    for (const [name, id] of value.tags) if (name === 'e') cancelled.add(id);
                }
                if (value.kind === 30100 && !campaigns.some(event => event.id === value.id)) campaigns.push(value);
                if (value.kind === 30100 && holdFirstAck) {
                    holdFirstAck = false;
                    confirmFirst = () => socket.send(JSON.stringify(['OK',value.id,true,'']));
                    return;
                }
                socket.send(JSON.stringify(['OK',value.id,true,'']));
                if (value.kind !== 23194) return;
                const request = JSON.parse(decrypt(value.content, mode));
                methods.push(request.method);
                assert.equal(request.method,'get_budget','budget verification attempted a wallet payment');
                assert.deepEqual(request.params,{});
                const event = signEvent({kind:23195,created_at:Math.floor(Date.now()/1000),tags:[['p',clientPubkey],['e',value.id]],content:encrypt(JSON.stringify({result_type:'get_budget',result:budget}),mode)},walletKey);
                pending.set(value.id,event); flush();
            }
        });
    });
    const page = await context.newPage();
    const errors = [];
    page.on('pageerror',error=>errors.push(error.message));
    await page.goto(runtime.base+'/browser-tests/upload.html');
    const check = () => page.evaluate(async connection => {
        const {default:ads} = await import('/src/console/nostr-ads.js');
        const client = ads.newConsoleNetwork();
        try { return {result:await client.checkWalletBudget(connection)}; }
        catch (_) { return {error:true}; }
        finally {client.close();}
    },connection);
    assert.deepEqual((await check()).result,{status:'limited',totalMsats:100000,usedMsats:12000,period:'never'});
    mode='nip04'; budget={};
    assert.equal((await check()).result.status,'unlimited');
    mode='nip44_v2';
    budget={total_budget:0,used_budget:0,renewal_period:'never'};
    assert.equal((await check()).result.status,'limited','zero limit was treated as unlimited');
    budget={total_budget:-1,used_budget:0,renewal_period:'never'};
    assert((await check()).error,'a malformed spending limit was accepted');
    supported=false;
    const count=methods.length;
    assert.equal((await check()).result.status,'unsupported');
    assert.equal(methods.length,count,'an unsupported method was sent to the wallet');
    const discovered = await page.evaluate(async () => {
        const {default:ads} = await import('/src/console/nostr-ads.js');
        const client=ads.newConsoleNetwork();
        try{return await client.discoverDelegates(['wss://relay.example']);}finally{client.close();}
    });
    assert.equal(discovered.profiles.length,2);
    assert.equal(discovered.profiles.find(event=>event.pubkey===walletPubkey).id,delegate.id,'older metadata replaced the current profile');
    assert(discovered.profiles.every(verifyEvent),'an unsigned profile reached the client');

    const direct = await page.evaluate(async key => {
        const {default:ads} = await import('/src/console/nostr-ads.js');
        const client = ads.newConsoleNetwork();
        try {return await client.lookupDelegate(['wss://relay.example'], key);}
        finally {client.close();}
    },walletPubkey);
    assert.deepEqual(direct.profiles.map(event => event.id), [delegate.id], 'first, stale profile masked website confirmation');

    const queriesBefore = discoveryQueries;
    await page.goto(runtime.base+'/src/console/');
    for (let attempt=0; attempt<100 && discoveryQueries<=queriesBefore; attempt++) await page.waitForTimeout(50);
    assert(discoveryQueries>queriesBefore,'opening the console did not automatically discover delegates');
    await page.goto(runtime.base+'/src/console/#new');
    await page.evaluate(async secret => {
        const {login}=await import('/src/console/components/session.js');
        await login('nsec',secret,'',[],()=>{});
    }, hex(key(1)));
    const card=page.locator(`.delegate-card[data-pubkey="${walletPubkey}"]`);
    await card.waitFor();
    assert.equal(await page.locator('#delegate-cards .delegate-card').count(),1,'malformed or unmarked profiles became delegate cards');
    assert.equal(await page.locator('#find-delegates, #check-wallet-budget').count(),0);
    await page.locator('#demo-banner').waitFor({state:'hidden'});
    assert.equal(await page.locator('[name="delegate"]').inputValue(),config.default_delegate);
    assert.equal(await page.locator('#nwcInfo').isVisible(),false);
    assert.equal(await page.locator('[name="nwc"]').inputValue(),'');
    await page.locator('[name="delegate"]').fill(config.testmode_config.default_delegate);
    assert.match(await page.locator('[name="delegate"]').evaluate(el=>el.validationMessage),/demo console/);
    assert.equal(await page.locator('#click-confirmation').isDisabled(),true);
    assert.equal(await page.locator(`[data-pubkey="${config.testmode_config.default_delegate}"]`).count(),0);
    await page.locator('[name="delegate"]').fill(config.default_delegate);
    assert.equal(await page.locator('#wallet-limit-warning').isVisible(),false);
    assert.equal(await card.locator('.delegate-verified').count(),0,'public metadata granted a verified badge');
    assert.match(await card.textContent(),/Public delegate/);
    assert.match(await card.textContent(),/1% service fee/);
    await card.click();
    assert(await page.locator('#delegate-trust-warning').isVisible());
    assert.equal(await page.locator('[name="delegate"]').inputValue(),walletPubkey);
    const calculated = await page.evaluate(async()=>{
        const {campaignBudget}=await import('/src/console/components/wallet-budget.js');
        const now=Date.parse('2026-10-24T12:00:00Z');
        return [campaignBudget('100','2026-10-27',now),campaignBudget('100','2026-10-24',now),campaignBudget('0','2026-10-27',now)];
    });
    assert.equal(calculated[0].days,3);
    assert.equal(calculated[0].totalMsats,300000);
    assert.equal(calculated[1],null);
    assert.equal(calculated[2],null);
    const tomorrow = new Date(Date.now()+86400000).toISOString().slice(0,10);
    await page.locator('[name="dailyBudget"]').fill('100');
    await page.locator('[name="expire_at"]').fill(tomorrow);
    let refreshes=0;
    const refresh=async()=>{
        await page.locator('[name="nwc"]').fill(connection+(++refreshes%2 ? ' ' : ''));
    };
    supported=true; mode='nip44_v2'; budget={};
    await refresh();
    await page.waitForFunction(()=>!document.querySelector('#wallet-limit-warning').hidden && document.querySelector('#wallet-budget-warning-detail').textContent.includes('no spending limit'));
    assert(await page.locator('#wallet-limit-warning #confirm-wallet-limit').isVisible());
    for (const width of [1366, 390, 320]) {
        await page.setViewportSize({width, height: 900});
        const box = await page.locator('#confirm-wallet-limit').boundingBox();
        const text = await page.locator('.wallet-confirm span').boundingBox();
        const distance = text.x - box.x - box.width;
        assert(box.width === 18 && distance >= 4 && distance <= 10 && Math.abs(box.y - text.y) < 3,
            'wallet acknowledgement is detached from its checkbox at ' + width);
    }
    await page.setViewportSize({width:1366,height:900});
    await page.locator('.wallet-confirm span').click();
    assert(await page.locator('#confirm-wallet-limit').isChecked());
    await page.locator('[name="dailyBudget"]').fill('101');
    assert.equal(await page.locator('#confirm-wallet-limit').isChecked(),false,'changing the campaign preserved an outdated confirmation');
    await page.locator('[name="dailyBudget"]').fill('100');
    budget={total_budget:112000,used_budget:12000,renewal_period:'never'};
    await refresh();
    await page.waitForFunction(()=>document.querySelector('#wallet-budget-status').dataset.state==='success');
    assert.match(await page.locator('#wallet-budget-status').textContent(),/100 sats/);
    assert.equal(await page.locator('#wallet-budget-confirm').isVisible(),false);
    await page.locator('[name="dailyBudget"]').fill('200');
    await page.waitForFunction(()=>document.querySelector('#wallet-budget-status').dataset.state==='success');
    await page.locator('[name="dailyBudget"]').fill('100');
    budget={total_budget:100000,used_budget:12000,renewal_period:'never'};
    await refresh();
    await page.waitForFunction(()=>document.querySelector('#wallet-budget-status').dataset.state==='success');
    assert.equal(await page.locator('#wallet-budget-confirm').isVisible(),false,'a lower budget should not require confirmation');
    await page.locator('[name="expire_at"]').fill(new Date(Date.now()+3*86400000).toISOString().slice(0,10));
    budget={total_budget:100000,used_budget:0,renewal_period:'daily',renews_at:Math.floor(Date.now()/1000)+3600};
    await refresh();
    await page.waitForFunction(()=>document.querySelector('#wallet-budget-status').textContent.includes('daily wallet limit'));
    assert(await page.locator('#wallet-limit-warning').isHidden());
    budget={total_budget:300000,used_budget:2000,renewal_period:'monthly',renews_at:Math.floor(Date.now()/1000)+3600};
    await refresh();
    await page.waitForFunction(()=>document.querySelector('#wallet-budget-status').textContent.includes('monthly wallet limit'));
    assert(await page.locator('#wallet-limit-warning').isHidden());
    budget={total_budget:301000,used_budget:2000,renewal_period:'monthly'};
    await refresh();
    await page.waitForFunction(()=>!document.querySelector('#wallet-limit-warning').hidden && document.querySelector('#wallet-budget-warning-detail').textContent.includes('monthly wallet limit'));
    assert(await page.locator('#wallet-budget-confirm').isVisible());
    const maxDate = new Date(Date.now() + 3650 * 86400000).toISOString().slice(0,10);
    const end = page.locator('[name="expire_at"]');
    assert.equal(await end.getAttribute('max'), maxDate);
    await end.fill(new Date(Date.now() + 3651 * 86400000).toISOString().slice(0,10));
    assert.equal(await end.evaluate(el=>el.validity.valid),false);
    await page.locator('#max-expiry').click();
    assert.equal(await end.inputValue(),maxDate);
    assert(await end.evaluate(el=>el.validity.valid));
    assert(await page.locator('#wallet-limit-warning').isHidden());
    await page.locator('[name="expire_at"]').fill(tomorrow);
    supported=false;
    await refresh();
    await page.waitForFunction(()=>!document.querySelector('#wallet-limit-warning').hidden && document.querySelector('#wallet-budget-warning-detail').textContent.includes('get_budget'));
    assert(await page.locator('#wallet-budget-confirm').isVisible());
    const approved = config.verified_delegates[0];
    await page.locator('[name="delegate"]').fill(approved);
    assert.equal(await page.locator('#delegate-trust-warning').isVisible(),false);
    await page.locator('[name="description"]').fill('Budget validation');
    await page.locator('[name="link"]').fill('https://example.com');
    await page.locator('[name="bid"]').fill('1');
    await page.locator('[name="expire_at"]').fill(new Date(Date.now()+86400000).toISOString().slice(0,10));
    await page.locator('[name="mimeType"]').selectOption('text/plain');
    await page.locator('#payloadText').fill('Test campaign');
    await page.locator('[name="callToAction"]').fill('Open');
    await page.locator('[name="context"]').fill('Independent budget verification');
    supported=true; budget={total_budget:120000,used_budget:0,renewal_period:'never'};
    await refresh();
    await page.waitForFunction(()=>!document.querySelector('#wallet-limit-warning').hidden && document.querySelector('#wallet-budget-warning-detail').textContent.includes('more than'));
    await page.locator('#submit').click();
    await page.waitForFunction(()=>document.querySelector('#error').textContent.includes('Confirm that this NWC'));
    budget={total_budget:100000,used_budget:0,renewal_period:'never'};
    await refresh();
    await page.waitForFunction(()=>document.querySelector('#wallet-budget-status').dataset.state==='success');
    budget={};
    await page.locator('#submit').click();
    await page.waitForFunction(()=>!document.querySelector('#wallet-limit-warning').hidden && document.querySelector('#wallet-budget-warning-detail').textContent.includes('no spending limit'));
    await page.waitForFunction(()=>document.querySelector('#error').textContent.includes('Confirm that this NWC'));
    assert(await page.locator('#wallet-budget-confirm').isVisible(),'fresh pre-publish check did not detect a removed limit');
    config.testmode=true; config.testmode_config.nwc=connection;
    await page.route('**/console/config.json',route=>route.fulfill({contentType:'application/json',body:JSON.stringify(config)}));
    await page.reload();
    await page.locator('#nwcInfo').waitFor();
    assert.match(await page.locator('#nwcInfo').textContent(),/Demo console/);
    await page.locator('#demo-banner').waitFor();
    assert.match(await page.locator('#demo-banner').textContent(),/Demo console/);
    assert(await page.locator('body').evaluate(el=>el.classList.contains('console-demo')));
    await page.locator('[name="delegate"]').fill(config.default_delegate);
    assert.match(await page.locator('[name="delegate"]').evaluate(el=>el.validationMessage),/production console/);
    await page.locator('[name="delegate"]').fill(config.testmode_config.default_delegate);
    assert.equal(await page.locator('[name="delegate"]').inputValue(),config.testmode_config.default_delegate);
    assert.equal(await page.locator('#wallet-limit-warning').isVisible(),false);
    assert.deepEqual(errors,[]);
    assert(published.every(kind=>kind===23194),'read-only checks published a campaign');
    await page.goto(runtime.base+'/src/console/#new');
    await page.evaluate(async secret => {
        const {login}=await import('/src/console/components/session.js');
        await login('nsec',secret,'',[],()=>{});
    }, hex(key(1)));
    await page.locator(`[data-pubkey="${walletPubkey}"] .delegate-select`).click();
    await page.waitForFunction(()=>!document.querySelector('#click-confirmation').disabled);
    const checkbox = await page.locator('#click-confirmation').boundingBox();
    const label = await page.locator('.click-confirmation-option label span').boundingBox();
    const gap = label.x - checkbox.x - checkbox.width;
    assert(checkbox.width >= 16 && gap >= 4 && gap <= 14 && Math.abs(checkbox.y - label.y) <= 3,
        'confirmation label is detached from its checkbox');
    assert.match(await page.locator('#click-confirmation-status').textContent(),/confirms an interaction/);
    await page.locator('#click-confirmation').check();
    await page.locator('#confirmation-setup').waitFor();
    assert(await page.locator('#add-creative').isEnabled());
    assert.equal(await page.locator('#confirmation-browser-code').textContent(), '');
    assert(await page.locator('#confirmation-draft').isVisible());
    assert.equal(await page.locator('#confirmation-integration').count(), 0);
    assert(await page.locator('#confirmation-server').isHidden());
    assert(await page.locator('#copy-confirmation-browser').isDisabled());
    await page.locator('[name="delegate"]').fill(hex(key(6)));
    assert(await page.locator('#click-confirmation').isChecked(),'changing delegate silently disabled confirmation');
    await page.locator('#click-confirmation').uncheck();
    assert(await page.locator('#click-confirmation').isDisabled(),'unsupported delegate could enable confirmation');
    await page.locator('[name="delegate"]').fill(walletPubkey);
    await page.locator('#click-confirmation').check();
    await page.locator('#campaign-name').fill('Summer collection');
    await page.locator('[name="description"]').fill('Confirmed website click');
    await page.locator('[name="link"]').fill('https://advertiser.example/landing?existing=1#section');
    await page.locator('[name="bid"]').fill('1');
    await page.locator('#maxRoutingFeeMsats').fill('7.5');
    await page.locator('[name="dailyBudget"]').fill('3000000.001');
    await page.locator('[name="expire_at"]').fill(new Date(Date.now()+86400000).toISOString().slice(0,10));
    await page.locator('[name="mimeType"]').selectOption('text/plain');
    await page.locator('#payloadText').fill('Click campaign');
    await page.locator('[name="callToAction"]').fill('Open');
    await page.locator('[name="context"]').fill('Website confirmation test');
    const campaignHTML = () => page.locator('#confirmation-browser-code').textContent();
    const draftHtml = await campaignHTML();
    assert(draftHtml.includes('https://delegate.example/confirm'));
    assert(await page.locator('#copy-confirmation-browser').isEnabled());
    await page.locator('[name="link"]').fill('https://other.example/new');
    assert.equal(await campaignHTML(),draftHtml);
    await page.locator('[name="link"]').fill('https://advertiser.example/landing?existing=1#section');
    assert.equal(await campaignHTML(), draftHtml);
    await page.locator('#submit').click();
    await page.locator('#submit').waitFor({state:'hidden'});
    await page.locator('#copy-confirmation-browser:enabled').waitFor();
    assert.equal(campaigns.length,1);
    const campaign=campaigns[0];
    assert(verifyEvent(campaign));
    const campaignTag = campaign.tags.find(tag => tag[0] === 'campaign');
    assert.match(campaignTag[1], /^[0-9a-f]{64}$/);
    assert.equal(campaignTag[2], 'Summer collection');
    assert.equal(campaign.tags.find(tag=>tag[0]==='k')[1],'interaction');
    const content=JSON.parse(campaign.content);
    assert.equal(content.max_routing_fee_msats,7500);
    assert.equal(content.interaction_confirmation,true);
    const destination = new URL(content.link);
    const creativeId = event => event.tags.find(tag => tag[0] === 'd')[1];
    const firstMarker = creativeId(campaign);
    assert.match(firstMarker,/^[0-9a-f]{64}$/);
    assert.equal(destination.href,'https://advertiser.example/landing?existing=1#section');
    const secret=JSON.parse(draftHtml.match(/"secret": ("[0-9a-f]{64}")/)[1]);
    const browserSnippet = await page.locator('#confirmation-browser-code').textContent();
    assert(browserSnippet.startsWith('<script>') && browserSnippet.endsWith('</script>'));
    assert.equal(browserSnippet, draftHtml);
    const websiteEndpoint = 'https://delegate.example/confirm';
    assert(browserSnippet.includes(websiteEndpoint) && browserSnippet.includes(firstMarker));
    assert(browserSnippet.includes(secret) && !browserSnippet.includes(campaign.id));
    assert(!browserSnippet.includes(campaignTag[1]), 'the group ID was used to confirm a creative');
    assert(await page.locator('#copy-confirmation-browser').isEnabled());
    await page.evaluate(() => {
        Object.defineProperty(navigator, 'clipboard', {
            configurable: true, value: {async writeText(text) { window.copiedConfirmationScript = text; }}
        });
    });
    await page.locator('#copy-confirmation-browser').click();
    const copied = await page.evaluate(() => window.copiedConfirmationScript);
    assert.equal(copied, browserSnippet);
    // Paste the exact clipboard contents into the advertiser's page and capture the browser POST.
    const website = await context.newPage();
    const visit = new URL(content.link);
    const offerId = 'c'.repeat(64);
    visit.hash += '&nostrads-bid-author='+campaign.pubkey+'&nostrads-bid-d='+firstMarker+'&nostrads-bid-offer='+offerId;
    await website.route('**/*', route => {
        if (route.request().isNavigationRequest()) {
            return route.fulfill({contentType:'text/html', body:`<!doctype html><body>${copied}</body>`});
        }
        return route.fulfill({status:204, headers:{'Access-Control-Allow-Origin':'*','Access-Control-Allow-Headers':'Content-Type'}});
    });
    const [post] = await Promise.all([website.waitForRequest(websiteEndpoint), website.goto(visit.href)]);
    assert.equal(post.method(), 'POST');
    assert.equal(post.headers().origin, visit.origin);
    assert.deepEqual(post.postDataJSON(), {author:campaign.pubkey,d:firstMarker,offer_id:offerId,secret});
    await website.close();

    // On an HTTP LAN the async Clipboard API is unavailable.
    await page.evaluate(() => {
        Object.defineProperty(navigator, 'clipboard', {configurable:true, value:undefined});
        document.execCommand = command => {
            if (command !== 'copy') return false;
            window.fallbackCopy = window.getSelection().toString();
            return true;
        };
    });
    await page.locator('#copy-confirmation-browser').click();
    assert.equal(await page.evaluate(() => window.fallbackCopy), browserSnippet);
    await page.evaluate(() => {
        window.getSelection().removeAllRanges();
        delete document.execCommand;
        delete navigator.clipboard;
    });

    const campaignShared=secp256k1.getSharedSecret(walletKey,'02'+campaign.pubkey).slice(1);
    const payload=JSON.parse(decrypt(campaign.tags.find(tag=>tag[0]==='D')[2],'nip44_v2',campaignShared));
    assert.equal(payload.confirmationSecret,secret);
    assert.equal(payload.dailyBudget,3000000001,'daily budget was truncated to a signed 32-bit integer');
    assert(!JSON.stringify(campaign).includes(secret),'confirmation secret was published in plaintext');
    assert.equal(await page.locator('#confirmation-copy-status').textContent(), 'HTML copied.');
    assert(await page.locator('#confirmation-language').isHidden());
    assert(await page.locator('#confirmation-server').isHidden());
    await mkdir(new URL('../build/qa/click-confirmation/',import.meta.url),{recursive:true});
    const desktop = page.viewportSize();
    for (const width of [desktop.width, 390]) {
        await page.setViewportSize({width, height:desktop.height});
        const setup = page.locator('#confirmation-setup');
        assert(await setup.evaluate(el => el.scrollWidth <= el.clientWidth + 1), 'HTML setup overflows at ' + width);
        await setup.screenshot({path:new URL(`../build/qa/click-confirmation/html-${width}.png`,import.meta.url).pathname});
    }
    await page.setViewportSize(desktop);
    await page.screenshot({path:new URL('../build/qa/click-confirmation/console-setup.png',import.meta.url).pathname,fullPage:true});
    await page.evaluate(event=>{
        location.hash='edit?'+new URLSearchParams({see:encodeURIComponent(JSON.stringify(event)),isLive:'true'});
    },campaign);
    await page.locator('#copy-confirmation-browser:enabled').waitFor();
    await page.getByRole('button', {name:'Copy HTML', exact:true}).waitFor();
    assert.equal(await page.locator('#confirmation-browser-code').textContent(), browserSnippet);
    assert(await page.locator('#confirmation-secret').isHidden());
    assert((await campaignHTML()).includes(secret),'campaign owner could not recover setup code');
    const originalView = page.url();
    await page.locator('.duplicate-creative').click();
    await page.getByRole('heading', {name:'Duplicate creative'}).waitFor();
    await page.getByRole('button', {name:'Publish creative', exact:true}).waitFor();
    assert.equal(await page.locator('#payloadText').inputValue(), 'Click campaign');
    assert.equal(await page.locator('[name="dailyBudget"]').inputValue(), '3000000.001');
    assert.equal(await page.locator('#maxRoutingFeeMsats').inputValue(), '7.5');
    assert.equal(await page.locator('#confirmation-secret').inputValue(), '');
    assert.equal(await page.locator('[name="link"]').inputValue(), 'https://advertiser.example/landing?existing=1#section');
    assert(!page.url().includes(secret));
    assert.equal(campaigns.length, 1);
    await page.goto(originalView);
    await page.locator('#add-creative').click();
    await page.getByRole('heading', {name:'Add creative'}).waitFor();
    await page.getByRole('button', {name:'Publish creative', exact:true}).waitFor();
    assert.equal(await page.locator('#campaign-name').inputValue(), campaignTag[2]);
    assert(await page.locator('#campaign-name').isDisabled());
    assert.equal(await page.locator('#payloadText').inputValue(), '');
    assert.equal(await page.locator('[name="dailyBudget"]').inputValue(), '');
    assert.equal(await page.locator('[name="link"]').inputValue(), 'https://advertiser.example/landing?existing=1#section');
    assert(await page.locator('#click-confirmation').isChecked());
    assert(await page.locator('#cancel').isHidden());
    await page.locator('#click-confirmation').uncheck();
    await page.locator('[name="description"]').fill('Square text creative');
    await page.locator('[name="size"]').selectOption('256x256');
    await page.locator('#payloadText').fill('New arrival');
    await page.locator('[name="dailyBudget"]').fill('25');
    await page.locator('[name="bid"]').fill('2');
    // Cached rows can appear before the relay confirms either bid. Hold the
    // response to check both states without depending on runner speed.
    const waitForCampaigns = () => page.waitForFunction(() =>
        !document.querySelector('#logout').hidden && document.querySelector('#refresh:enabled') &&
        document.querySelector('#console-status')?.textContent.includes('Last updated'));
    let releaseBids;
    bidGate = new Promise(resolve => { releaseBids = resolve; });
    try {
        await page.locator('#submit').click();
        await page.locator('.campaign-toggle').waitFor({timeout:4000});
        assert.equal(await page.locator('#published-count').textContent(), '0');
        assert(await page.locator('#refresh').isDisabled());
        await page.getByRole('button',{name:'Edit campaign'}).click({timeout:2000});
        const description = page.locator('.creative [name="description"]').first();
        await description.fill('Edited while offline', {timeout:3000});
        assert(await page.locator('#submit').isDisabled());
        assert(await page.locator('#save-campaign').isDisabled());
        assert(await page.locator('#campaign-sync').isVisible());
        assert(await page.locator('#toggle-campaign').isDisabled());
    } finally {
        bidGate = null;
        releaseBids();
    }
    await page.locator('#submit:enabled').waitFor();
    assert.equal(await page.locator('.creative [name="description"]').first().inputValue(), 'Edited while offline');
    assert.match(await page.locator('#publish-summary').textContent(), /^1 creative to publish/,
        'an untouched live sibling must not be queued for replacement');
    await page.locator('.creative').last().evaluate(card => { card.open = true; });
    await page.locator('.creative [name="description"]').last().fill('Edited after refresh');
    assert.match(await page.locator('#publish-summary').textContent(), /^2 creatives to publish/);
    await page.locator('#campaigns-nav').click();
    await waitForCampaigns();
    assert.equal(campaigns.length, 2);
    const variant = campaigns[1];
    assert(verifyEvent(variant));
    assert.deepEqual(variant.tags.find(tag => tag[0] === 'campaign'), campaignTag);
    assert.notEqual(variant.tags.find(tag => tag[0] === 'd')[1], campaign.tags.find(tag => tag[0] === 'd')[1]);
    assert(!published.includes(5), 'adding a creative cancelled another bid');
    assert.equal(JSON.parse(variant.content).link, 'https://advertiser.example/landing?existing=1#section');
    const otherPayload = JSON.parse(decrypt(variant.tags.find(tag => tag[0] === 'D')[2], 'nip44_v2', campaignShared));
    assert.equal(otherPayload.dailyBudget, 25000);
    assert.equal(otherPayload.confirmationSecret, undefined);
    assert.equal(await page.locator('#campaign-count').textContent(), '1');
    assert.equal(await page.locator('#published-count').textContent(), '1');
    assert.match(await page.locator('.campaign-toggle').textContent(), /2 creatives/);
    // A login without any local copies should reconstruct both signed bids.
    await page.evaluate(() => localStorage.clear());
    await page.reload();
    await page.locator('#editor-login, .empty-state button').first().waitFor();
    await page.evaluate(async secret => {
        const {login} = await import('/src/console/components/session.js');
        await login('nsec', secret, '', [], () => {});
    }, hex(key(1)));
    await waitForCampaigns();
    await page.locator('.campaign-toggle').click();
    assert.equal(await page.locator('.campaign-variants .campaign-row').count(), 2);
    assert.equal(await page.locator('#saved-count').textContent(), '0');
    assert.match(await page.locator('.campaign-toggle').textContent(), /Summer collection/);
    assert.match(await page.locator('.campaign-toggle .bid-cell').textContent(), /Varies/);
    await page.screenshot({path:new URL('../build/qa/campaign-group.png',import.meta.url).pathname,fullPage:true});
    await page.locator('#campaign-search').fill('square text');
    assert.equal(await page.locator('.campaign-variants .campaign-row').count(), 1);
    assert.match(await page.locator('.campaign-toggle').textContent(), /1 of 2 creatives/);
    const squareRow = page.locator('.campaign-variants .campaign-line').filter({hasText:'Square text creative'});
    await squareRow.getByRole('button',{name:'Preview creative'}).click();
    const modal = page.getByRole('dialog',{name:'Ad preview'});
    assert.match(await modal.locator('[data-field="preview"]').textContent(),/New arrival/);
    await modal.getByRole('button',{name:'Close ad preview'}).click();
    assert.equal(await page.locator('#campaign-search').inputValue(),'square text');
    // Hold the editor's first data request so the uninitialized form cannot flash or accept edits.
    const categories = '**/console/data/categories.json';
    let resume;
    const gate = new Promise(resolve => { resume = resolve; });
    await page.route(categories, async route => {
        await gate;
        await route.continue();
    }, {times:1});
    try {
        const pending = page.waitForRequest(categories);
        await page.getByRole('button',{name:'Edit campaign'}).click();
        await pending;
        assert(await page.locator('#payloadText').isHidden(), 'creative text was editable before restoration');
    } finally {
        resume();
    }
    await page.locator('#copy-confirmation-browser:enabled').waitFor();
    assert.equal(await campaignHTML(), browserSnippet, 'an unconfirmed creative changed the campaign script');
    const editableSquare = page.locator('.creative').filter({hasText:'Square text creative'});
    if (!await editableSquare.evaluate(card=>card.open)) await editableSquare.locator('summary').first().click();
    assert(await editableSquare.locator('.edit-creative').isHidden());
    await editableSquare.locator('[name="description"]:enabled').waitFor();
    const squareText = editableSquare.locator('[data-field="payloadText"]');
    assert.equal(await squareText.inputValue(), 'New arrival');
    await squareText.fill('Updated text');
    await editableSquare.locator('[name="dailyBudget"]').fill('25');
    await page.locator('#submit').click();
    await waitForCampaigns();
    assert.equal(campaigns.length, 3);
    assert.deepEqual(campaigns[2].tags.find(tag => tag[0] === 'campaign'), campaignTag);
    assert.equal(creativeId(campaigns[2]),creativeId(variant));
    assert.deepEqual([...cancelled], [variant.id], 'only withdraw the superseded revision');
    await page.locator('.campaign-toggle').click();
    assert.equal(await page.locator('.campaign-variants .campaign-row').count(), 2);
    page.once('dialog', dialog => dialog.accept());
    await squareRow.getByRole('button',{name:'Pause creative'}).click();
    await page.locator('.campaign-tools [data-action="play"]').first().waitFor();
    await page.locator('.campaign-toggle').click();
    assert.deepEqual([...cancelled], [variant.id, campaigns[2].id]);
    assert.equal(await page.locator('.campaign-variants .published').count(), 1);
    assert.equal(await page.locator('.campaign-variants .paused').count(), 1);
    console.log('Creative grouping passed across publication, relay-only recovery, replacement and cancellation.');
    assert.deepEqual(errors,[]);
    const unsafe = '<img src=x onerror="window.delegateInjection=true"><script>window.delegateInjection=true</script>';
    additionalDelegates = Array.from({length: 9}, (_, index) => profile(key(index + 10), now,
        [['t', 'nip-ad:delegate']], {name: index ? `Other delegate ${index}` : unsafe,
            about: unsafe, website: 'javascript:window.delegateInjection=true', verified: true}));
    additionalDelegates.push(profile(key(21), now, [['t', 'nip-ad:delegate']],
        {name: {invalid:'name'}, about: ['invalid description']}));
    config.verified_delegates.push(walletPubkey);
    await page.goto(runtime.base+'/src/console/?security=rows#new');
    await page.waitForFunction(()=>document.querySelectorAll('#delegate-cards .delegate-card').length===11);
    const list=page.locator('#delegate-cards');
    assert.equal(await list.locator('.delegate-card').first().getAttribute('data-pubkey'),walletPubkey,
        'the verified delegate was not first');
    assert.equal(await list.locator('.delegate-verified').count(),1,'a profile granted itself verification');
    assert.equal(await list.locator('img, script, iframe, svg, [onerror]').count(),0,'profile markup became active DOM');
    assert((await list.textContent()).includes(unsafe),'profile text was not rendered as plain text');
    assert.equal(await list.locator('a').count(),0,'an unsafe profile URL became a link');
    assert.equal(await page.evaluate(()=>window.delegateInjection),undefined);
    const layout=await list.evaluate(el=>({direction:getComputedStyle(el).flexDirection,
        overflow:getComputedStyle(el).overflowY,scroll:el.scrollHeight>el.clientHeight,
        horizontal:el.scrollWidth>el.clientWidth}));
    assert.equal(layout.direction,'column');assert.equal(layout.overflow,'auto');
    assert(layout.scroll);assert.equal(layout.horizontal,false);
    await page.setViewportSize({width:390,height:844});
    assert.equal(await list.evaluate(el=>el.scrollWidth>el.clientWidth),false,'mobile delegate rows overflowed');
    await list.locator('.delegate-card').last().scrollIntoViewIfNeeded();
    assert(await list.evaluate(el=>el.scrollTop>0),'delegate rows could not be scrolled');
    assert.deepEqual(errors,[]);
    console.log('Delegate rows passed: verified first, vertical scrolling, mobile layout and inert hostile metadata.');
    console.log('Console discovery and wallet budget tests passed (tagged signed profiles, automatic queries, NIP-04/44, campaign allowance, signed click campaigns, encrypted secrets, setup recovery).');
    // One edit session, two independent bids. A signer may stop between them.
    await page.setViewportSize({width:1366,height:900});
    const alternateKey = key(30);
    const alternate = profile(alternateKey, now, [['t','nip-ad:delegate']], {
        name:'Second delegate', 'nostrads:bid_difficulty': 8, 'nostrads:interaction_confirmation': {url:'https://second.example/v2/orders/received'}
    });
    additionalDelegates.push(alternate);
    await page.goto(runtime.base+'/src/console/?creative-test#new');
    await page.locator('#campaign-name').fill('Station opening');
    const cards = page.locator('#creative-list > .creative');
    const first = cards.nth(0);
    const second = cards.nth(1);
    const field = (card, name) => card.locator(`[name="${name}"]`);
    async function fillCreative(card, title, size, daily) {
        await field(card,'description').fill(title);
        await field(card,'link').fill('https://advertiser.example/shared');
        await field(card,'bid').fill('2');
        await field(card,'expire_at').fill(tomorrow);
        await field(card,'mimeType').selectOption('text/plain');
        await field(card,'size').selectOption(size);
        await card.locator('[data-field="payloadText"]').fill(title + ' ad');
        await field(card,'callToAction').fill('Visit');
        await field(card,'context').fill('Station visitors');
        await field(card,'dailyBudget').fill(daily);
    }
    await first.locator(`[data-pubkey="${walletPubkey}"] .delegate-select`).click();
    await fillCreative(first, 'Launch', '512x256', '12');
    await field(first,'clickConfirmation').check();
    await first.locator('.duplicate-creative').click();
    await second.locator('[name="description"]').waitFor();
    for (const name of ['description','link','bid','expire_at','mimeType','size','callToAction','context','dailyBudget','delegate']) {
        assert.equal(await field(second,name).inputValue(),await field(first,name).inputValue(),name);
    }
    assert.equal(await second.locator('[data-field="payloadText"]').inputValue(), 'Launch ad');
    assert(await field(second,'clickConfirmation').isChecked());
    assert.equal(await page.locator('#confirmation-count').textContent(), '2 creatives');
    await second.locator('.remove-creative').click();
    assert.equal(await page.locator('#confirmation-count').textContent(), '1 creative');
    assert(await first.evaluate(el=>el.open));
    const beforeGroup = campaigns.length;
    await page.locator('#add-creative').click();
    await second.locator('[name="description"]').waitFor();
    assert.equal(await field(second,'delegate').inputValue(),walletPubkey);
    assert.equal(await field(second,'description').inputValue(),'');
    assert.equal(await field(second,'clickConfirmation').isChecked(),false);
    assert.equal(await first.evaluate(el=>el.open),false);
    await page.locator('#submit').click();
    assert.equal(campaigns.length,beforeGroup,'invalid second creative allowed the first bid to publish');
    await fillCreative(second, 'Opening hours', '256x256', '22');
    await second.locator(`[data-pubkey="${alternate.pubkey}"] .delegate-select`).click();
    await field(second,'clickConfirmation').check();
    const sharedHtml = await campaignHTML();
    assert.equal(await page.locator('#creative-list + #confirmation-setup').count(), 1);
    assert.equal(await page.locator('#creative-list button:has-text("Copy HTML")').count(),0);
    assert.equal(await page.getByRole('button', {name:'Copy HTML'}).count(),1);
    await page.locator('#append-creative').click();
    assert.equal(await campaignHTML(), sharedHtml);
    await cards.nth(2).locator('.remove-creative').click();
    assert.equal(await cards.count(),2);
    await second.locator(':scope > summary').click();
    assert.equal(await second.evaluate(el=>el.open),true);
    assert.match(await page.locator('#publish-summary').textContent(),/Combined daily budget 34 sats/);
    assert.equal(await page.evaluate(()=> {
        const ids = [...document.querySelectorAll('#adForm [id]')].map(el=>el.id);
        return new Set(ids).size === ids.length &&
            [...document.querySelectorAll('.creative label[for]')].every(label=>label.control?.closest('.creative')===label.closest('.creative'));
    }),true,'creative controls share IDs or labels');
    await second.locator('[data-field="open-preview"]').click();
    assert.match(await second.locator('[data-field="preview"]').textContent(),/Opening hours ad/);
    await second.getByRole('button',{name:'Close ad preview'}).click();
    for (const width of [1366,390,320]) {
        await page.setViewportSize({width,height:900});
        await page.evaluate(()=>scrollTo(0,0));
        assert(await page.evaluate(()=>document.documentElement.scrollWidth <= innerWidth), 'editor overflow at ' + width);
        await page.screenshot({path:new URL(`../build/qa/campaign-drafts-${width}.png`,import.meta.url).pathname});
    }
    await page.setViewportSize({width:1366,height:900});
    // Fail before signing the second bid. Real signing, encryption and relay acknowledgements
    // are still used for both accepted bids.
    await page.evaluate(async () => {
        const {default:ads} = await import('/src/console/nostr-ads.js');
        const original = ads.newAdvertiserClient;
        let attempted = 0;
        ads.newAdvertiserClient = (...args) => {
            const client = original(...args);
            const publish = client.publish;
            client.publish = (...params) => {
                if (++attempted === 2) throw new Error('Second signature cancelled');
                return publish(...params);
            };
            return client;
        };
    });
    await page.locator('#submit').click();
    await page.locator('#error').waitFor();
    assert.match(await page.locator('#error').textContent(),/Creative 2.*Second signature cancelled/);
    assert.equal(campaigns.length,beforeGroup + 1);
    assert(await field(first,'description').isDisabled());
    assert(await field(second,'description').isEnabled());
    assert(await page.locator('#campaign-name').isDisabled());
    await page.getByRole('button',{name:'Publish remaining'}).click();
    await page.locator('#submit').waitFor({state:'hidden'});
    assert.equal(await campaignHTML(), sharedHtml);
    assert.equal(await page.locator('#confirmation-count').textContent(), '2 creatives');
    assert(await page.locator('#confirmation-server').isHidden());
    assert.equal(campaigns.length,beforeGroup + 2,'a previously published creative was submitted twice');
    const pair = campaigns.slice(beforeGroup);
    const campaignTags = pair.map(event=>event.tags.find(tag=>tag[0]==='campaign'));
    assert.deepEqual(campaignTags[0],campaignTags[1]);
    assert.equal(campaignTags[0][2],'Station opening');
    assert.notEqual(pair[0].id,pair[1].id);
    const secrets = [];
    for (const [index, bid] of pair.entries()) {
        assert(verifyEvent(bid));
        const marker = creativeId(bid);
        assert.match(marker, /^[0-9a-f]{64}$/);
        assert(sharedHtml.includes(marker));
        const delegated = bid.tags.find(tag=>tag[0]==='D');
        assert.equal(delegated[1], index === 0 ? walletPubkey : alternate.pubkey);
        assert(sharedHtml.includes(index === 0 ? 'https://delegate.example/confirm' : 'https://second.example/v2/orders/received'));
        const sharedKey = secp256k1.getSharedSecret(index === 0 ? walletKey : alternateKey,'02'+bid.pubkey).slice(1);
        const settings = JSON.parse(decrypt(delegated[2], 'nip44_v2', sharedKey));
        assert.equal(settings.dailyBudget,[12000,22000][index]);
        assert(sharedHtml.includes(settings.confirmationSecret));
        secrets.push(settings.confirmationSecret);
    }
    assert.notEqual(secrets[0],secrets[1]);
    assert(secrets.every(secret => sharedHtml.includes(secret)));
    const landingPage = await context.newPage();
    const submissions = [];
    await landingPage.route('**/*', route => {
        if (route.request().isNavigationRequest()) {
            return route.fulfill({contentType:'text/html', body:`<!doctype html><body>${sharedHtml}</body>`});
        }
        if (route.request().method() === 'POST') submissions.push(route.request().url());
        return route.fulfill({status:204, headers:{'Access-Control-Allow-Origin':'*','Access-Control-Allow-Headers':'Content-Type'}});
    });
    for (const bid of pair) {
        await landingPage.goto('about:blank');
        const url = new URL(JSON.parse(bid.content).link);
        url.hash = 'nostrads-bid-author='+bid.pubkey+'&nostrads-bid-d='+creativeId(bid)+'&nostrads-bid-offer='+offerId;
        const path = bid === pair[0] ? 'https://delegate.example/confirm' : 'https://second.example/v2/orders/received';
        await Promise.all([landingPage.waitForResponse(path),landingPage.goto(url.href)]);
        assert.deepEqual(submissions.splice(0),[path]);
    }
    await landingPage.close();

    await page.locator('#confirmation-setup').screenshot({path:new URL('../build/qa/click-confirmation/campaign.png',import.meta.url).pathname});
    // Publish a copy of a signed creative and check that the original stays live.
    const cancellationsBeforeCopy = [...cancelled];
    await page.evaluate(async () => {
        const {localStorageKey} = await import('/src/console/components/options.js');
        localStorage.removeItem(await localStorageKey('events'));
    });
    await page.goto(runtime.base+'/src/console/#edit?'+new URLSearchParams({
        see: encodeURIComponent(JSON.stringify(pair[0])), isLive: 'true'
    }));
    await page.locator('#copy-confirmation-browser:enabled').waitFor();
    assert.equal(await campaignHTML(), sharedHtml, 'reopening a creative lost its siblings');
    assert(secrets.every(secret => sharedHtml.includes(secret)));
    await page.locator('.duplicate-creative').click();
    await page.getByRole('heading', {name:'Duplicate creative'}).waitFor();
    await page.locator('#payloadText').fill('Different text');
    await page.locator('#submit').click();
    await page.locator('#submit').waitFor({state:'hidden'});
    await page.locator('#copy-confirmation-browser:enabled').waitFor();
    const duplicate = campaigns.at(-1);
    assert.deepEqual([...cancelled], cancellationsBeforeCopy);
    assert.equal(campaigns.length,beforeGroup + 3);
    assert(verifyEvent(duplicate));
    assert.deepEqual(duplicate.tags.find(tag=>tag[0]==='campaign'),campaignTags[0]);
    const tag = (event, name) => event.tags.find(tag=>tag[0]===name)[1];
    assert.notEqual(tag(duplicate,'d'),tag(pair[0],'d'));
    assert.equal(JSON.parse(duplicate.content).payload,'Different text');
    const marker = creativeId;
    assert.notEqual(marker(duplicate),marker(pair[0]));

    assert.equal(await page.locator('#confirmation-count').textContent(), '3 creatives');
    for (const event of [duplicate, ...pair]) assert((await campaignHTML()).includes(marker(event)));
    assert(!(await campaignHTML()).includes(duplicate.id));

    // Switching from replacement to duplication must preserve edits and the live original.
    await page.goto(runtime.base+'/src/console/#edit?'+new URLSearchParams({
        edit: encodeURIComponent(JSON.stringify(pair[0])), isLive: 'true'
    }));
    await page.getByRole('button', {name:'Publish replacement', exact:true}).waitFor();
    await page.locator('#payloadText').fill('Edited copy');
    await page.locator('#max-expiry').click();
    const latest = await page.locator('[name="expire_at"]').inputValue();
    await page.locator('#nwc').fill(config.testmode_config.nwc);
    await page.getByRole('button', {name:'Save as a new creative'}).click();
    await page.getByRole('button', {name:'Publish creative', exact:true}).waitFor();
    assert.match(page.url(), /#edit\?duplicate=/);
    assert.equal(await page.locator('[name="dailyBudget"]').inputValue(), '12');
    assert.equal(await page.locator('#nwc').inputValue(), config.testmode_config.nwc);
    await page.locator('#submit').click();
    await page.locator('#submit').waitFor({state:'hidden'});
    await page.waitForFunction(()=>!document.querySelector('#copy-confirmation-browser')?.disabled || !document.querySelector('#confirmation-draft').textContent.includes('Loading'));
    assert.equal(await page.locator('#copy-confirmation-browser').isEnabled(),true,await page.locator('#confirmation-draft').textContent());
    assert.deepEqual([...cancelled], cancellationsBeforeCopy);
    assert.equal(campaigns.length,beforeGroup + 4);
    assert.equal(JSON.parse(campaigns.at(-1).content).payload,'Edited copy');
    assert.equal(Number(tag(campaigns.at(-1), 'expiration')), Date.parse(latest) / 1000);
    assert.deepEqual(errors,[]);
    console.log('Multiple drafts, validation, independent setup, partial publication and retry passed.');
    // Three image creatives, two languages, two categories and one shared wallet.
    const host = 'https://blossom.primal.net';
    const uploaded = new Map(), downloads = [];
    const unavailable = new Set();
    await page.route('https://**/*',async (route) => {
        const request = route.request();
        const url = new URL(request.url());
        const headers = {'Access-Control-Allow-Origin':'*'};
        if (url.pathname === '/upload') {
            if (url.origin !== host) return route.abort();
            const bytes = request.postDataBuffer();
            const hash = createHash('sha256').update(bytes).digest('hex');
            const address = host + '/' + hash + '.png';
            uploaded.set(address,bytes);
            return route.fulfill({status:201,contentType:'application/json',headers,body:JSON.stringify({
                url:address,sha256:hash,size:bytes.length,type:'image/png',uploaded:now
            })});
        }
        if (!uploaded.has(url.href)) return route.abort();
        downloads.push(url.href);
        if (unavailable.has(url.href)) return route.fulfill({status:404,headers,body:''});
        return route.fulfill({status:200,contentType:'image/png',headers,body:uploaded.get(url.href)});
    });
    await page.goto(runtime.base+'/src/console/?images#new');
    page.setDefaultTimeout(9000);
    const photoCount = campaigns.length;
    const beforeImages = privateEvents.size;
    await page.locator('#campaign-name').fill('Three images');
    await first.locator('[data-pubkey="'+walletPubkey+'"] .delegate-select').click();
    await fillCreative(first,'Image one','256x256','21');
    budget = {total_budget:18000, used_budget:0, renewal_period:'never'};
    const customWallet = connection + '&lud16=test%40example.org';
    await field(first,'nwc').fill(customWallet);
    await field(first,'clickConfirmation').check();
    const files = await page.evaluate(() => ['red','blue','green'].map((color,index)=>{
        const canvas = document.createElement('canvas');
        canvas.width = canvas.height = 256;
        const ctx = canvas.getContext('2d');
        ctx.fillStyle = color;
        ctx.fillRect(0,0,256,256);
        return canvas.toDataURL('image/png').split(',')[1];
    }));
    async function setImage(card,n) {
        await field(card,'mimeType').selectOption('image/png');
        await card.locator('[data-field="payloadImage"]').setInputFiles({
            name:'draft'+n+'.png',mimeType:'image/png',buffer:Buffer.from(files[n],'base64')
        });
    }
    await setImage(first,0);
    const selectChoice = async (card, name, value) => {
        const select = field(card,name).locator('..').locator('..');
        await select.locator('.choices__input--cloned').click();
        await select.locator('.choices__list--dropdown [data-value="'+value+'"]').click();
        await page.keyboard.press('Escape');
    };
    for (const [name, values] of [['category',['150','151']],['languages',['en','it']]]) {
        for (const value of values) await selectChoice(first,name,value);
    }
    await first.locator('.duplicate-creative').click();
    await field(second,'description').fill('Image two');
    await setImage(second,1);
    await second.locator('.duplicate-creative').click();
    const third = cards.nth(2);
    await field(third,'description').fill('Image three');
    await setImage(third,2);
    for (const card of [first,second,third]) {
        assert(await field(card,'clickConfirmation').isChecked());
        assert.equal(await field(card,'nwc').inputValue(),customWallet);
        for (const [name,values] of [['category',['150','151']],['languages',['en','it']]]) {
            const selected = await field(card,name).evaluate(el=>Array.from(el.selectedOptions,o=>o.value).sort());
            assert.deepEqual(selected,values);
        }
        assert.equal(await card.locator('.choices__list--multiple .choices__item').count(),4);
    }
    const chips = third.locator('.choices__list--multiple .choices__item');
    const colors = await chips.evaluateAll(items => items.map(item => {
        const {backgroundColor,color} = getComputedStyle(item);
        return [backgroundColor,color];
    }));
    for (const [bg,fg] of colors) {
        assert.equal(bg,'rgb(65, 49, 88)');
        assert.equal(fg,'rgb(247, 243, 255)');
    }
    assert.equal(await third.locator('[data-field="preview"]').isVisible(),true);
    await cards.evaluateAll(items => items.forEach(item => { item.open = true; }));
    for (const width of [320,390,600,768,801,1024,1101,1366]) {
        await page.setViewportSize({width,height:900});
        await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
        const overflow = await page.evaluate(() => {
            const elements = document.querySelectorAll('.creative-tools, .editor-actions, .editor-action-buttons, .creative > summary, [data-field="preview"]');
            return Array.from(elements).filter(el => {
                const rect = el.getBoundingClientRect();
                if (el.dataset.field === 'preview') {
                    const box = el.parentElement.getBoundingClientRect();
                    if (Math.abs(rect.left + rect.width / 2 - box.left - box.width / 2) > 1) return true;
                }
                return rect.width && (rect.left < -1 || rect.right > innerWidth + 1);
            }).map(el => [el.className || el.tagName, el.getBoundingClientRect().left, el.getBoundingClientRect().right]);
        });
        assert.deepEqual(overflow,[],`editor alignment at ${width}`);
        assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth),`editor overflow at ${width}`);
    }
    await cards.evaluateAll(items => items.forEach((item,i) => { item.open = i === 2; }));
    await third.locator('.editor-fields').screenshot({path:new URL('../build/qa/creative-live.png',import.meta.url).pathname});
    await page.locator('#save-campaign').click();
    await page.waitForFunction(()=>document.querySelector('#campaign-action-status').textContent.includes('Saved privately'));
    assert.equal(campaigns.length,photoCount);
    assert.equal(uploaded.size,0);
    assert(privateEvents.size>=beforeImages+6);
    for (const event of privateEvents.values()) {
        assert(verifyEvent(event));
        const raw = JSON.stringify(event);
        for (const value of ['Three images','Image two',connection,'draft1.png',files[0].slice(0,72)]) assert(!raw.includes(value));
    }
    const cleanLogin = async (wait = true) => {
        await page.evaluate(()=>localStorage.clear());
        await page.goto(runtime.base+'/src/console/?clean='+Date.now()+'#campaigns');
        await page.waitForFunction(()=>!document.querySelector('#login').disabled);
        await page.evaluate(async key => {
            const {login}=await import('/src/console/components/session.js');
            await login('nsec',key,'',[],()=>{});
        }, hex(key(1)));
        if (wait) await waitForCampaigns();
    };
    const groupRow = page.locator('.campaign-line').filter({has:page.locator('.campaign-toggle .campaign-name',{hasText:'Three images'})});
    await cleanLogin();
    await groupRow.locator('.campaign-toggle').click();
    const draftRow = page.locator('.campaign-variants .campaign-line').filter({hasText:'Image two'});
    await draftRow.getByRole('button',{name:'Preview creative'}).click();
    await page.waitForFunction(()=>document.querySelector('dialog[open] [data-field="preview"]')?.style.backgroundImage.includes('blob:'));
    await page.keyboard.press('Escape');
    assert.equal(uploaded.size,0);
    await groupRow.getByRole('button',{name:'Edit campaign'}).click();
    await page.locator('#adForm:visible').waitFor();
    assert.equal(await cards.count(),3);
    assert.equal(await first.locator('[data-field="payloadImage"]').evaluate(el=>el.files[0].size),Buffer.from(files[0],'base64').length);
    assert.equal(await field(second,'nwc').inputValue(),customWallet);
    assert(await field(second,'clickConfirmation').isChecked());
    assert(!page.url().includes('walletconnect'));
    assert(!await page.evaluate(()=>JSON.stringify(localStorage).includes('walletconnect')));
    const missing = createHash('sha256').update(Buffer.from(files[1],'base64')).digest('hex');
    unavailable.add(host + '/' + missing + '.png');
    await page.locator('#submit').click();
    await page.locator('#error').waitFor();
    assert.match(await page.locator('#error').textContent(),/Creative 2.*Cannot load the image/);
    assert.equal(campaigns.length,photoCount+1);
    assert(await field(first,'description').isDisabled());
    unavailable.clear();
    await page.locator('#submit').click();
    await page.locator('#submit').waitFor({state:'hidden'});
    assert.equal(await page.locator('#error').isVisible(),false);
    assert.equal(campaigns.length,photoCount+3);
    assert.equal(uploaded.size,3);
    const images = campaigns.slice(photoCount);
    assert.equal(new Set(images.map(e=>JSON.parse(e.content).payload)).size,3);
    for (const event of images) {
        assert.equal(JSON.parse(event.content).interaction_confirmation,true);
        const tags = name=>event.tags.filter(tag=>tag[0]===name).map(tag=>tag[1]).sort();
        assert.deepEqual(tags('l'),['en','it']);
        assert.deepEqual(tags('t'),['150','151']);
        assert(uploaded.has(JSON.parse(event.content).payload));
    }
    await page.waitForFunction(()=>Array.from(document.querySelectorAll('[data-field="preview"]')).every(el=>el.style.backgroundImage.includes('blob:')));
    assert(downloads.length>=6);
    assert.equal(await first.locator('[data-field="payloadImage"]').evaluate(el=>el.files.length),0);
    await first.locator('summary').first().click();
    const eventsBefore = published.length;
    await first.locator('[data-field="preview"]').click();
    assert.equal(context.pages().length,1);
    assert.equal(published.length,eventsBefore);
    await cleanLogin();
    await groupRow.getByRole('button',{name:'Edit campaign'}).click();
    await page.locator('#adForm:visible').waitFor();
    assert.equal(await cards.count(),3);
    assert.equal(await first.locator('.choices__list--multiple .choices__item').count(),4);
    page.once('dialog',d=>d.accept());
    rejectPrivate = true;
    await page.locator('#toggle-campaign').click();
    await page.locator('#error').waitFor();
    assert(images.every(event=>!cancelled.has(event.id)));
    rejectPrivate = false;
    page.once('dialog',d=>d.accept());
    await page.locator('#toggle-campaign').click();
    await groupRow.getByRole('button',{name:'Resume'}).waitFor();
    assert(images.every(event=>cancelled.has(event.id)));
    // A lagging relay can replay a withdrawn bid after another accepted kind 5.
    staleBids = true;
    await cleanLogin();
    assert.equal(await groupRow.locator('.status-pill').innerText(),'Paused');
    assert(Number(await page.locator('#saved-count').innerText()) >= 1);
    await groupRow.getByRole('button',{name:'Edit campaign'}).click();
    await page.locator('#adForm:visible').waitFor();
    assert.equal(await page.locator('#toggle-campaign').innerText(),'Resume campaign');
    await page.locator('#toggle-campaign:enabled').waitFor();
    assert.equal(await field(second,'nwc').inputValue(),customWallet);
    assert(await field(first,'clickConfirmation').isChecked());
    assert.equal(await cards.count(),3);
    await cleanLogin();
    page.on('dialog',d=>d.accept());
    await groupRow.getByRole('button',{name:'Resume'}).click();
    await page.locator('#adForm:visible').waitFor();
    await page.waitForFunction(()=>document.querySelector('#submit')?.hidden || document.querySelector('#error')?.innerText);
    assert.equal(await page.locator('#error').textContent(),'');
    await page.locator('#copy-confirmation-browser:enabled').waitFor();
    assert.equal(campaigns.length,photoCount+6);
    assert.equal(await page.locator('#confirmation-count').textContent(),'3 creatives');
    const resumed = campaigns.slice(-3);
    const creativeMarker = creativeId;
    assert.deepEqual(resumed.map(creativeMarker).sort(),images.map(creativeMarker).sort());
    assert.equal(new Set([...images,...resumed].map(creativeId)).size,3);
    await cleanLogin();
    await groupRow.locator('.campaign-toggle').click();
    const rows = page.locator('.campaign-group').filter({has:groupRow}).locator('.campaign-variants .campaign-line');
    assert.equal(await rows.count(),3);
    const beforePreview = published.length;
    const beforeDownloads = downloads.length;
    await rows.first().getByRole('button',{name:'Preview creative'}).click();
    await page.waitForFunction(()=>document.querySelector('dialog[open] [data-field="preview"]')?.style.backgroundImage.includes('blob:'));
    await modal.locator('[data-field="preview"]').click();
    assert.equal(context.pages().length,1);
    assert.equal(published.length,beforePreview);
    assert(downloads.length>beforeDownloads);
    await page.keyboard.press('Escape');
    await rows.first().getByRole('button',{name:'Pause creative'}).click();
    await groupRow.getByRole('button',{name:'Resume'}).waitFor();
    assert.equal(resumed.filter(event=>cancelled.has(event.id)).length,1);
    await groupRow.getByRole('button',{name:'Edit campaign'}).click();
    await page.locator('#adForm:visible').waitFor();
    assert.equal(await cards.count(),3);
    assert.equal(await page.locator('.toggle-creative').filter({hasText:'Resume'}).count(),1);
    assert.equal(await page.locator('.toggle-creative').filter({hasText:'Pause'}).count(),2);
    // Duplicate from signed public data, even when the editor has no local copy.
    await first.locator('.duplicate-creative').click();
    const copy = cards.last();
    await page.waitForFunction(()=>document.querySelectorAll('#creative-list .creative').length === 4);
    assert.equal(await field(copy,'nwc').inputValue(),customWallet);
    assert(await field(copy,'clickConfirmation').isChecked());
    assert.equal(await copy.locator('.choices__list--multiple .choices__item').count(),4);
    assert(uploaded.has(await copy.locator('[data-field="payloadImage"]').getAttribute('data-existing-image-url')));
    await field(copy,'description').fill('Edited duplicate');
    await page.locator('#save-campaign').click();
    await page.waitForFunction(()=>document.querySelector('#campaign-action-status').textContent.includes('Saved privately'));
    await cleanLogin();
    await groupRow.locator('.campaign-toggle').click();
    assert.equal(await rows.count(),4);
    assert.equal(await rows.filter({hasText:'Paused'}).count(),1);
    assert.equal(await rows.filter({hasText:'Edited duplicate'}).count(),1);
    assert.equal(campaigns.length,photoCount+6);
    assert.equal(uploaded.size,3);
    assert.deepEqual(errors,[]);
    console.log('Private save, account recovery, three independent uploads, verified previews, pause and resume passed.');
    // Simulate an existing owner logging in on a device with no cached campaign data.
    const groupId = 'c'.repeat(64);
    const old = images.map((image,index) => {
        const content = JSON.parse(image.content);
        delete content.interaction_confirmation;
        delete content.conversion_days;
        content.click_confirmation = true;
        content.link = 'https://store.example/offer?color=blue&nostrads_creative=old&nostrads_offer=$OFFER_ID#top';
        const tags = image.tags.filter(t => t[0] !== 'nonce').map(t => {
            if (t[0] === 'k') return ['k','click'];
            if (t[0] === 'd') return ['d','legacy-id-' + index];
            if (t[0] === 'campaign') return ['campaign',groupId,'Legacy collection'];
            return t;
        });
        return signEvent({kind:30100,created_at:now-120,content:JSON.stringify(content),tags},key(1));
    });
    assert(old.every(event=>verifyEvent(event) && event.pubkey === images[0].pubkey));
    campaigns.push(...old);
    config.testmode = false;
    const defaults = config.default_relays;
    config.default_relays = ['wss://silent.example', 'wss://healthy.example'];
    // An unrelated unreadable draft must not keep the public editor locked.
    const unreadable = 'nostrads:live:draft:' + 'f'.repeat(64);
    privateEvents.set(unreadable, signEvent({
        kind:30078, created_at:now, tags:[['d',unreadable],['t','nostrads:live:draft']], content:'unreadable'
    }, key(1)));
    silentReads = true;
    await cleanLogin(false);
    const legacy = page.locator('.campaign-line').filter({has:page.locator('.campaign-name',{hasText:'Legacy collection'})});
    await legacy.waitFor();
    assert.match(await legacy.textContent(),/Republish/);
    await legacy.locator('.campaign-toggle').click();
    const previousRows = page.locator('.campaign-group').filter({has:legacy}).locator('.campaign-variants .campaign-line');
    const beforeUpgrade = published.length;
    await previousRows.first().getByRole('button',{name:'Preview creative'}).click();
    await page.waitForFunction(()=>document.querySelector('dialog[open] [data-field="preview"]')?.style.backgroundImage.includes('blob:'));
    await modal.locator('[data-field="preview"]').click();
    assert.equal(context.pages().length,1);
    assert.equal(published.length,beforeUpgrade);
    await page.keyboard.press('Escape');
    await legacy.getByRole('button',{name:'Edit campaign'}).click();
    await page.locator('#adForm:visible').waitFor();
    await page.waitForFunction(()=>Array.from(document.querySelectorAll('#creative-list [name="nwc"]')).filter(el=>el.value && !el.disabled).length===3,null,{timeout:13000}).catch(async e=>{
        console.log('legacy fields',await cards.evaluateAll(items=>items.map(item=>[item.querySelector('[name="nwc"]').value.length,item.querySelector('[name="dailyBudget"]').value.length,item.querySelector('[name="nwc"]').disabled,item.querySelector('[data-field="duplicate-note"]').textContent,item.querySelector('.creative-state').textContent])));
        throw e;
    });
    assert.equal(await cards.count(),3);
    for(const card of await cards.all()) {
        assert.equal(await field(card,'link').inputValue(),'https://store.example/offer?color=blue#top');
        assert.equal(await field(card,'nwc').inputValue(),customWallet);
        assert(await field(card,'clickConfirmation').isChecked());
    }
    await page.locator('#submit:enabled').waitFor({timeout:10000});
    assert(await page.locator('#campaign-sync').isHidden());
    assert.match(await page.locator('#campaign-action-status').textContent(), /private drafts could not be opened/);
    privateEvents.delete(unreadable);
    silentReads = false;
    holdFirstAck = true;
    const publication = page.getByRole('dialog',{name:'Publish campaign'});
    const proceed = publication.getByRole('button',{name:'Yes', exact:true});
    const stop = publication.getByRole('button',{name:'No', exact:true});
    const warning = page.locator('#relay-warning');
    const meter = page.locator('#publication-progress progress');
    const counts = () => meter.evaluate(el => [el.value,el.max]);
    await page.locator('#submit').click();
    await warning.waitFor({timeout:12000});
    assert(await publication.evaluate(el=>el.matches(':modal')));
    assert.deepEqual(await counts(), [5,16]);
    assert.match(await warning.innerText(), /Waiting for a relay/);
    assert(await stop.isHidden());
    assert(await proceed.isHidden(), 'no bypass before a positive ACK');
    assert(await page.locator('#submit').isDisabled());
    confirmFirst();
    await proceed.waitFor();
    assert.deepEqual(await counts(), [5.5,16]);
    assert.equal(await warning.innerText(), 'Published, but some relays haven’t responded. Continue anyway?');
    assert.equal(delayedBids.length, 1);
    // A late second ACK resumes automatically. The next creative waits in turn.
    delayedBids[0](true);
    await page.waitForFunction(() => document.querySelector('#publication-creative').innerText.includes('Creative 2'));
    assert(await proceed.isHidden());
    await proceed.waitFor();
    assert.equal(delayedBids.length, 2);
    assert.deepEqual(await counts(), [10.5,16]);
    assert(await page.locator('#publication-progress.relay-warning').isVisible());
    for (const width of [1366,390]) {
        await page.setViewportSize({width,height:900});
        assert(await publication.evaluate(el=>el.scrollWidth <= el.clientWidth && el.getBoundingClientRect().right <= innerWidth));
        assert(await stop.isVisible());
        await publication.screenshot({path:new URL(`../build/qa/relay-progress-${width}.png`,import.meta.url).pathname});
    }
    await proceed.click();
    await page.locator('#submit').waitFor({state:'hidden',timeout:12000});
    await page.locator('#publication-progress').waitFor({state:'hidden'});
    assert.equal(delayedBids.length, 3, 'one write per creative, one decision per campaign');
    delayedBids[1](true);
    assert(await warning.isHidden());
    await page.setViewportSize({width:1366,height:900});
    assert(silentWrites.includes(30078) && silentWrites.includes(30100) && silentWrites.includes(5));
    const republished = campaigns.slice(-3);
    assert.deepEqual(republished.map(creativeId).sort(),old.map(creativeId).sort());
    assert(republished.every(event=>verifyEvent(event) && tag(event,'k')==='interaction' && tag(event,'nonce')));
    const originalHtml = await campaignHTML();
    for(const event of republished) assert(originalHtml.includes(creativeId(event)));
    // A slow relay and an unrelated unreadable draft must not lock a published creative.
    privateEvents.set(unreadable, signEvent({
        kind:30078, created_at:now, tags:[['d',unreadable],['t','nostrads:live:draft']], content:'unreadable'
    }, key(1)));
    silentReads = true;
    await cleanLogin(false);
    // Keep the owner's signer busy while the editor loads public fields.
    await page.evaluate(async () => {
        const {default: api} = await import('/src/console/nostr-ads.js');
        const create = api.newAdvertiserClient;
        const gate = new Promise(resolve => { window.releaseSettings = resolve; });
        api.newAdvertiserClient = (...args) => {
            const client = create(...args);
            const read = client.getCreativeSettings;
            client.getCreativeSettings = async event => {
                await gate;
                if (!window.signerRetried) {
                    window.signerRetried = true;
                    throw new Error('Declined by signer');
                }
                return read(event);
            };
            return client;
        };
    });
    await legacy.getByRole('button',{name:'Edit campaign'}).click();
    await page.locator('#adForm:visible').waitFor();
    assert(await page.locator('#campaign-sync').isVisible());
    await field(first,'description').fill('Edited during sync');
    assert.equal(await field(first,'nwc').inputValue(), '');
    await field(first,'dailyBudget').fill('43');
    assert(await page.locator('#submit').isDisabled());
    assert(await page.locator('#copy-confirmation-browser').isDisabled());
    await page.evaluate(() => window.releaseSettings());
    const retrySettings = first.getByRole('button',{name:'Retry with signer'});
    await retrySettings.waitFor();
    assert(await field(first,'description').isEnabled());
    assert(await field(first,'nwc').isEnabled());
    assert(await page.locator('#copy-confirmation-browser').isDisabled());
    await retrySettings.click();
    await retrySettings.waitFor({state:'hidden'});
    await page.locator('#submit:enabled').waitFor({timeout:18000});
    assert.match(await page.locator('#campaign-action-status').innerText(),/private drafts could not be opened/);
    assert.equal(await field(first,'description').inputValue(), 'Edited during sync');
    assert.equal(await field(first,'dailyBudget').inputValue(), '43');
    assert.equal(await field(first,'nwc').inputValue(), customWallet);
    await page.locator('#copy-confirmation-browser:enabled').waitFor();
    assert.equal(await campaignHTML(), originalHtml);
    assert.match(await page.locator('#publish-summary').textContent(), /1 creative to publish/);
    privateEvents.delete(unreadable);
    silentReads = false;
    await cleanLogin();
    await legacy.getByRole('button',{name:'Show campaign HTML'}).click();
    await page.locator('#copy-confirmation-browser:enabled').waitFor({timeout:18000}).catch(async e=>{
        console.log('HTML status',await page.locator('#confirmation-draft').textContent());
        throw e;
    });
    assert.equal(await campaignHTML(),originalHtml);
    await first.evaluate(el=>el.open=true);
    assert(await first.locator('.edit-creative').isHidden());
    await first.locator('[name="description"]:enabled').waitFor();
    assert.equal(await campaignHTML(),originalHtml,'an edit must retain all stable routes');
    await first.locator('[data-field="confirmation-method"]').selectOption('server');
    await page.locator('#confirmation-server summary').click();
    const rotated = await page.locator('#confirmation-secret').inputValue();
    assert.match(rotated,/^[0-9a-f]{64}$/);
    assert(!originalHtml.includes(rotated) && !(await campaignHTML()).includes(rotated));
    assert((await campaignHTML()).includes('/nostrads/confirm/'));
    await second.evaluate(el => el.open = true);
    await field(second,'description').fill('Keep this revision in the editor');
    // Partial consent expires with the previous publish. A refusal before
    // the first OK must not count as a slow relay or unlock the button.
    holdFirstAck = true;
    await page.locator('#submit').click();
    await warning.waitFor();
    assert.equal(delayedBids.length, 4);
    delayedBids[3](false);
    assert.match(await warning.innerText(), /Waiting for a relay/);
    assert(await proceed.isHidden());
    confirmFirst();
    await proceed.waitFor();
    assert.deepEqual(await counts(), [5.5,11]);
    assert.equal(await warning.innerText(), 'Published, but some relays didn’t confirm. Continue anyway?');
    await stop.click();
    await page.locator('#publication-progress').waitFor({state:'hidden'});
    assert.equal(delayedBids.length, 4, 'No must stop before sending the next creative');
    assert(await field(first,'description').isDisabled());
    assert(await field(second,'description').isEnabled());
    assert.equal(await field(second,'description').inputValue(), 'Keep this revision in the editor');
    assert(await page.locator('#submit').isEnabled());
    assert.match(await page.locator('#campaign-action-status').innerText(), /Remaining creatives were not published/);
    config.default_relays = defaults;
    console.log('Relay progress passed for slow, negative and late confirmations, with one decision per publish.');
    const rotatedHtml = await campaignHTML();
    await cleanLogin();
    await legacy.getByRole('button',{name:'Show campaign HTML'}).click();
    await page.locator('#copy-confirmation-browser:enabled').waitFor({timeout:18000}).catch(async e=>{
        console.log('HTML status',await page.locator('#confirmation-draft').textContent());
        throw e;
    });
    assert.equal(await campaignHTML(),rotatedHtml);
    assert.equal(await page.locator('#confirmation-secret').inputValue(),rotated);
    assert.deepEqual(errors,[]);
    console.log('Legacy recovery, three signed replacements, stable tracking and rotation survived clean login.');
    // A disconnected socket queues the event before the relay ACK timer starts.
    // Retry on the same client to verify that the timed-out queue is discarded.
    const saveOffline = () => page.evaluate(async () => {
        const {default:api} = await import('/src/console/nostr-ads.js');
        const client = window.offlineClient ??= api.newAdvertiserClient(['wss://offline.example'],api.generatePrivateKey(),[]);
        const key = 'nostrads:live:draft:' + 'b'.repeat(64);
        const guard = new Promise((_, reject) => setTimeout(() => reject(new Error('Unbounded write')), 15000));
        try {
            const saved = await Promise.race([client.savePrivate(key, '{}'),guard]);
            return saved.kind;
        } catch (error) { return error.message; }
    });
    assert.match(await saveOffline(), /No relay confirmed/);
    offline = false;
    assert.equal(await saveOffline(),30078);
    assert.equal(retriedWrites,1);
    await page.evaluate(() => window.offlineClient.close());
    assert.deepEqual(errors,[]);
    console.log('Offline relay timeout and retry passed.');
    await context.close();
} finally {await runtime.close();}
