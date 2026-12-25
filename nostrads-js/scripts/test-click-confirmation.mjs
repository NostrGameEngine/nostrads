import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import vm from 'node:vm';
import {browserConfirmationSnippet, confirmationEndpoint, confirmationSnippet} from '../src/console/components/click-confirmation.js';

const author = 'a'.repeat(64), offer = 'b'.repeat(64), secret = '01'.repeat(32);
const endpoint = 'https://delegate.example/confirm';
const link = 'https://store.example/landing?lang=en#pricing';
const d = 'creative/à&+<\/script>';
const browser = {endpoint, secret, link, d, mode:'browser'};
const server = {...browser, d:'shop', mode:'server', secret:'ab'.repeat(32)};
for (const url of ['http://delegate.example/confirm', endpoint + '?secret=bad', endpoint + '#bad', 'https://user:password@delegate.example/confirm']) {
    assert.equal(confirmationEndpoint({'nostrads:interaction_confirmation': {url}}), null);
}
const html = browserConfirmationSnippet(author, [browser,server]);
assert(!html.includes(server.secret));
assert.equal(html.split('</script>').length,2);
assert.throws(() => browserConfirmationSnippet(author, [browser,browser]));
const encoded = id => '#pricing&nostrads-bid-author=' + author + '&nostrads-bid-d=' +
    encodeURIComponent(id) + '&nostrads-bid-offer=' + offer;
function submit(hash) {
    const calls = [];
    vm.runInNewContext(html.slice(8,-9), {
        URLSearchParams, URL, location:{hash, origin:new URL(link).origin},
        fetch:async (url, opts) => calls.push({url:url.href, data:JSON.parse(opts.body)})
    });
    return calls;
}
const expected = {author,d,offer_id:offer,secret};
assert.deepEqual(submit(encoded(d)), [{url:endpoint,data:expected}]);
const [forward] = submit(encoded(server.d));
assert.equal(new URL(forward.url).origin,new URL(link).origin);
assert.deepEqual(forward.data, {author,d:server.d,offer_id:offer});
for (const hash of ['',encoded('unrelated'),encoded(d).replace(author,offer),encoded(d)+'&nostrads-bid-d=foo',
    encoded(d).replace(offer,'bad'),encoded(d)+'&nostrads-bid-author='+author,encoded(d)+'&nostrads-bid-offer='+offer]) {
    assert.deepEqual(submit(hash),[]);
}
const node = confirmationSnippet('node',author,server);
let handler, response, sent;
vm.runInNewContext(node, {
    app:{post:(route,parser,callback) => {
        assert.equal(route,new URL(forward.url).pathname);
        handler=callback;
    }},
    express:{json:()=>{}},
    process:{env:{NOSTRADS_SECRET_73686F70:server.secret}},
    AbortSignal,
    fetch:async (url,options) => {
        assert.equal(url,endpoint);
        sent = JSON.parse(options.body);
        return {ok:true};
    }
});
const req = {get:()=>new URL(link).origin,body:forward.data};
const res = {sendStatus:code=>{response=code;}};
await handler({...req,body:{...forward.data,author:offer}},res);
assert.equal(response,400);
assert(!sent);
await handler(req,res);
assert.equal(response,204);
assert.deepEqual(sent,{...forward.data,secret:server.secret});
for (const language of ['python','php']) {
    const snippet = confirmationSnippet(language,author,server);
    assert(!snippet.includes(server.secret));
    const args = language === 'python' ? ['python3','-c','import sys; compile(sys.stdin.read(),"confirmation","exec")'] : ['php','-l'];
    const run = spawnSync(args[0],args.slice(1),{input:snippet,encoding:'utf8'});
    if (run.error?.code !== 'ENOENT') assert.equal(run.status,0,run.stderr);
}
console.log('Campaign HTML, routing, duplicate fields and backend snippets passed.');
