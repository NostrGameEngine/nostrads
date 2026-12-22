import assert from 'node:assert/strict';
import {createHmac} from 'node:crypto';
import {EventEmitter} from 'node:events';
import {createRequire} from 'node:module';
import {spawnSync} from 'node:child_process';
import {mkdir, writeFile} from 'node:fs/promises';
import vm from 'node:vm';
import {browserConfirmationSnippet, confirmationEndpoint, confirmationSnippet} from '../src/console/components/click-confirmation.js';

const endpoint = 'https://delegate.example/confirm';
const bid = 'a'.repeat(64), offer = 'b'.repeat(64), secret = '01'.repeat(32);
assert.equal(confirmationEndpoint({'nostrads:click_confirmation': {url: endpoint}}), endpoint);
for (const url of ['http://delegate.example/confirm', endpoint + '?secret=bad', endpoint + '#bad', 'https://user:password@delegate.example/confirm']) {
    assert.equal(confirmationEndpoint({'nostrads:click_confirmation': {url}}), null);
}
assert.equal(confirmationEndpoint({'nostrads:click_confirmation': {}}), null);
const landing = 'https://advertiser.example/landing';
const suffix = bid.slice(0, 24);
const variable = 'NOSTRADS_CONFIRMATION_SECRET_' + suffix.toUpperCase();
const script = browserConfirmationSnippet(bid);
assert(script.startsWith('<script>') && script.endsWith('</script>'));
assert(!script.includes(secret) && !script.includes(endpoint), 'browser snippet includes server-only data');
assert.throws(() => browserConfirmationSnippet('<script>'), /Invalid bid ID/);
const scriptRequests = [];
for (const query of ['?nostrads_offer=' + offer, '?nostrads_offer=invalid', '', '?nostrads_offer=' + offer + '&nostrads_offer=' + offer]) {
    vm.runInNewContext(script.slice('<script>'.length, -'</script>'.length), {
        URL, URLSearchParams, location: new URL(landing + query),
        async fetch(url, options) { scriptRequests.push({url, options}); }
    });
}
assert.equal(scriptRequests.length, 1, 'script sent an invalid or ambiguous offer ID');
const browserRequest = scriptRequests[0];
assert.equal(browserRequest.url.href, 'https://advertiser.example/nostrads/confirm/' + bid);
assert.equal(browserRequest.options.method, 'POST');
assert.equal(browserRequest.options.mode, 'same-origin');
assert.equal(browserRequest.options.redirect, 'error');
assert.deepEqual(JSON.parse(browserRequest.options.body), {offer_id: offer});

// Two creatives can point at the same landing page and use different delegates.
const markers = ['3'.repeat(32), '4'.repeat(32)];
const ids = [bid, 'c'.repeat(64)];
const urls = markers.map(marker => landing + '?nostrads_creative=' + marker);
const visits = [];
const handlers = [];
const secrets = [secret, '02'.repeat(32)];
const confirmations = [];
const sandbox = vm.createContext({
    app: {use(fn) { handlers.push(fn); }},
    require: createRequire(import.meta.url), Buffer, Date, AbortSignal, setTimeout, console,
    process: {env: Object.fromEntries(ids.map((id,i) => ['NOSTRADS_CONFIRMATION_SECRET_' + id.slice(0,24).toUpperCase(), secrets[i]]))},
    async fetch(url, options) {confirmations.push({url, options}); return {ok:true,status:200};}
});
for (const [i, id] of ids.entries()) {
    const html = browserConfirmationSnippet(id, urls[i]);
    vm.runInNewContext(html.slice(8,-9), {
        URL, URLSearchParams, location:new URL(urls[1] + '&nostrads_offer=' + offer),
        async fetch(url) { visits.push(url.pathname); }
    });
    vm.runInContext(confirmationSnippet('node', endpoint, id, urls[i]), sandbox);
}
assert.deepEqual(visits, ['/nostrads/confirm/' + ids[1]]);
const sharedResponse = new EventEmitter();
sharedResponse.statusCode = 200;
for (const handler of handlers) handler({method:'GET',path:'/landing',
    query:{nostrads_offer:offer,nostrads_creative:markers[1]}},sharedResponse,()=>{});
sharedResponse.emit('finish');
await new Promise(resolve => setImmediate(resolve));
assert.equal(confirmations.length,1);
const matching = JSON.parse(confirmations[0].options.body);
assert.equal(matching.bid_id, ids[1]);
assert.equal(confirmations[0].options.headers['X-NostrAds-Signature'],
    createHmac('sha256',Buffer.from(secrets[1],'hex'))
        .update(`nostrads-click\n${ids[1]}\n${offer}\n${matching.timestamp}`).digest('hex'));

const signedRequests = [];
let routeHandler;
const nodeEndpoint = confirmationSnippet('node', endpoint, bid, landing, 'browser');
vm.runInNewContext(nodeEndpoint, {
    app: {post(path, parser, handler) {
        assert.equal(path, browserRequest.url.pathname);
        routeHandler = handler;
    }},
    require(name) {
        if (name === 'express') return {json({limit}) {assert.equal(limit, 256); return () => {}; }};
        return createRequire(import.meta.url)(name);
    }, process: {env: {[variable]: secret}},
    Buffer, Date, AbortSignal, setTimeout, console,
    async fetch(url, options) {signedRequests.push({url, options}); return {ok: true, status: 200};}
});
const send = (origin, body, type = 'application/json') => routeHandler({
    get: name => name === 'Origin' ? origin : null,
    is: expected => type === expected,
    body
}, {sendStatus: code => code});
assert.equal(await send('https://unrelated.example', {offer_id: offer}), 403);
assert.equal(await send(browserRequest.url.origin, {offer_id: offer}, 'text/plain'), 415);
assert.equal(await send(browserRequest.url.origin, {offer_id: 'invalid'}), 400);
assert.deepEqual(signedRequests, []);
assert.equal(await send(browserRequest.url.origin, JSON.parse(browserRequest.options.body)), 204);
assert.equal(signedRequests.length, 1);
const forwarded = signedRequests[0];
const confirmation = JSON.parse(forwarded.options.body);
assert.equal(forwarded.url, endpoint);
assert.equal(confirmation.bid_id, bid);
assert.equal(confirmation.offer_id, offer);
assert.equal(forwarded.options.headers['X-NostrAds-Signature'], createHmac('sha256', Buffer.from(secret, 'hex'))
    .update(`nostrads-click\n${bid}\n${offer}\n${confirmation.timestamp}`).digest('hex'));
assert(!JSON.stringify(signedRequests).includes(secret));

const requests = [];
let middleware;
const node = confirmationSnippet('node', endpoint, bid, 'https://advertiser.example/landing?existing=1#section');
vm.runInNewContext(node, {
    app: {use(callback) { middleware = callback; }},
    require: createRequire(import.meta.url), process: {env: {[variable]: secret}},
    Buffer, Date, AbortSignal, setTimeout, console,
    async fetch(url, options) { requests.push({url, options}); return {ok: true, status: 200}; }
});
const response = new EventEmitter();
response.statusCode = 200;
middleware({method: 'GET', path: '/landing', query: {nostrads_offer: offer}}, response, () => {});
response.emit('finish');
await new Promise(resolve => setImmediate(resolve));
assert.equal(requests.length, 1);
const {url, options} = requests[0];
const body = JSON.parse(options.body);
assert.equal(url, endpoint);
assert.equal(options.method, 'POST');
assert.equal(options.redirect, 'error');
assert.deepEqual(Object.keys(body).sort(), ['bid_id', 'offer_id', 'timestamp']);
assert.equal(body.bid_id, bid);
assert.equal(body.offer_id, offer);
assert.equal(options.headers['X-NostrAds-Signature'], createHmac('sha256', Buffer.from(secret, 'hex'))
    .update(`nostrads-click\n${bid}\n${offer}\n${body.timestamp}`).digest('hex'));
assert(!JSON.stringify(requests).includes(secret), 'secret leaked into the confirmation request');
for (const input of [undefined, 'invalid', [offer]]) {
    const ignored = new EventEmitter(); ignored.statusCode = 200;
    middleware({method: 'GET', path: '/landing', query: {nostrads_offer: input}}, ignored, () => {});
    ignored.emit('finish');
}
assert.equal(requests.length, 1, 'malformed offer ID triggered a confirmation');
const python = confirmationSnippet('python', endpoint, bid, urls[0]);
const pythonEndpoint = confirmationSnippet('python', endpoint, bid, landing, 'browser');
const checked = spawnSync('python3', ['-c', 'import ast,sys; ast.parse(sys.stdin.read())'], {input: python, encoding: 'utf8'});
assert.equal(checked.status, 0, checked.stderr);
const exercised = spawnSync('python3', ['-c', `
import hashlib, hmac, json, os, sys, types
from io import BytesIO
data = json.load(sys.stdin)
calls = []
requests = types.ModuleType('requests')
def post(url, **kwargs):
    calls.append((url, kwargs))
    return types.SimpleNamespace(status_code=200)
requests.post = post
requests.RequestException = Exception
sys.modules['requests'] = requests
flask = types.ModuleType('flask')
class Params(dict):
    def getlist(self, name):
        return [self.get(name)]
flask.request = types.SimpleNamespace(method='GET', path='/landing', args=Params(nostrads_offer=data['offer'], nostrads_creative='${markers[0]}'))
sys.modules['flask'] = flask
class App:
    def after_request(self, callback):
        return callback
    def post(self, path):
        assert path == '/nostrads/confirm/' + data['bid']
        return lambda callback: callback
os.environ['${variable}'] = data['secret']
namespace = {'app': App()}
exec(data['source'], namespace)
response = types.SimpleNamespace(status_code=200)
assert namespace['nostrads_landing_response_${suffix}'](response) is response
assert len(calls) == 1
url, options = calls[0]
body = options['json']
assert url == data['endpoint'] and body['bid_id'] == data['bid'] and body['offer_id'] == data['offer']
message = 'nostrads-click\\n' + body['bid_id'] + '\\n' + body['offer_id'] + '\\n' + str(body['timestamp'])
expected = hmac.new(bytes.fromhex(data['secret']), message.encode(), hashlib.sha256).hexdigest()
assert options['headers']['X-NostrAds-Signature'] == expected
assert options['allow_redirects'] is False
flask.request.method = 'POST'
namespace['nostrads_landing_response_${suffix}'](response)
assert len(calls) == 1
calls.clear()
exec(data['browser_source'], namespace)
flask.request.headers = {'Origin': 'https://unrelated.example'}
flask.request.is_json = True
flask.request.stream = BytesIO(json.dumps({'offer_id': data['offer']}).encode())
assert namespace['nostrads_click_endpoint_${suffix}']() == ('', 403)
flask.request.headers['Origin'] = 'https://advertiser.example'
assert namespace['nostrads_click_endpoint_${suffix}']() == ('', 204)
assert len(calls) == 1 and calls[0][0] == data['endpoint']
body = calls[0][1]['json']
assert body['bid_id'] == data['bid'] and body['offer_id'] == data['offer']
message = 'nostrads-click\\n' + body['bid_id'] + '\\n' + body['offer_id'] + '\\n' + str(body['timestamp'])
assert calls[0][1]['headers']['X-NostrAds-Signature'] == hmac.new(bytes.fromhex(data['secret']), message.encode(), hashlib.sha256).hexdigest()
`], {input: JSON.stringify({source: python, browser_source: pythonEndpoint, endpoint, bid, offer, secret}), encoding: 'utf8'});
assert.equal(exercised.status, 0, exercised.stderr);
const php = confirmationSnippet('php', endpoint, bid, urls[0]);
const phpEndpoint = confirmationSnippet('php', endpoint, bid, landing, 'browser');
assert(php.includes("hex2bin($secret)"));
for (const snippet of [node, python, php]) {
    assert(!snippet.includes(secret), 'generated code embeds a credential');
    assert(snippet.includes('NOSTRADS_CONFIRMATION_SECRET'));
    assert(snippet.includes('nostrads_offer'));
    assert(snippet.includes(bid));
}
for (const snippet of [nodeEndpoint, pythonEndpoint, phpEndpoint]) {
    assert(!snippet.includes(secret) && snippet.includes('NOSTRADS_CONFIRMATION_SECRET'));
    assert(snippet.includes(browserRequest.url.pathname));
}
await mkdir(new URL('../build/qa/click-confirmation/', import.meta.url), {recursive: true});
await writeFile(new URL('../build/qa/click-confirmation/php-snippet-test.php', import.meta.url), `<?php
namespace NostrAdsRuntimeTest;
const CURLOPT_POST=1, CURLOPT_RETURNTRANSFER=2, CURLOPT_CONNECTTIMEOUT=3, CURLOPT_TIMEOUT=4,
    CURLOPT_HTTPHEADER=5, CURLOPT_POSTFIELDS=6, CURLINFO_HTTP_CODE=7;
$captured=[];
function curl_init($url) { return $url; }
function curl_setopt_array($url, $options) { $GLOBALS['captured'][]=[$url,$options]; }
function curl_exec($handle) { return '{}'; }
function curl_getinfo($handle,$option) { return 200; }
function curl_close($handle) {}
$_GET['nostrads_offer']='${offer}';
$_GET['nostrads_creative']='${markers[0]}';
$_SERVER['REQUEST_METHOD']='GET';
putenv('${variable}=${secret}');
${php.replace(/^<\?php/, '').replace(/\?>$/, '')}
if(count($captured)!==1) throw new \\RuntimeException('Confirmation missing');
[$url,$options]=$captured[0];
$body=json_decode($options[CURLOPT_POSTFIELDS],true);
$expected=hash_hmac('sha256',"nostrads-click\\n".$body['bid_id']."\\n".$body['offer_id']."\\n".$body['timestamp'],hex2bin('${secret}'));
if($url!=='${endpoint}' || $body['bid_id']!=='${bid}' || $body['offer_id']!=='${offer}' ||
    $options[CURLOPT_HTTPHEADER][1]!=='X-NostrAds-Signature: '.$expected) throw new \\RuntimeException('Invalid confirmation');
echo "PHP confirmation snippet runtime passed\\n";
`);
console.log('Click confirmation snippets passed: HTML submission, Node/Python signing, malformed input and secret isolation.');
