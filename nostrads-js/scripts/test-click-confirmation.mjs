import assert from 'node:assert/strict';
import {createHmac} from 'node:crypto';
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
const script = browserConfirmationSnippet([{bidId:bid,link:landing}]);
assert(script.includes(landing.replace('/landing', '/nostrads/confirm/' + bid)));
assert(!script.includes('BID_ID'));
assert.throws(() => browserConfirmationSnippet([{bidId:bid,link:'invalid'}]), /Invalid landing page/);
assert(script.startsWith('<script>') && script.endsWith('</script>'));
assert(!script.includes(secret) && !script.includes(endpoint), 'browser snippet includes server-only data');
assert.throws(() => browserConfirmationSnippet([{bidId:'<script>',link:landing}]), /Invalid bid ID/);
const scriptRequests = [];
for (const query of [
    '?nostrads_offer=' + offer,
    '?nostrads_offer=invalid',
    '',
    '?nostrads_offer=' + offer + '&nostrads_offer=' + offer,
    '?nostrads_offer=' + offer + '&nostrads_creative=' + encodeURIComponent(landing)
]) {
    vm.runInNewContext(script.slice('<script>'.length, -'</script>'.length), {
        URL, URLSearchParams, location: new URL(landing + query),
        async fetch(url, options) { scriptRequests.push({url:new URL(url), options}); }
    });
}
assert.equal(scriptRequests.length, 1, 'script sent an invalid or ambiguous offer ID');
const browserRequest = scriptRequests[0];
assert.equal(browserRequest.url.href, 'https://advertiser.example/nostrads/confirm/' + bid);
assert.equal(browserRequest.options.method, 'POST');
assert.equal(browserRequest.options.mode, 'same-origin');
assert.equal(browserRequest.options.redirect, 'error');
assert.deepEqual(JSON.parse(browserRequest.options.body), {offer_id: offer});

// One installation handles both previously published bids and new, editable creatives.
const markers = ['3'.repeat(32), '4'.repeat(64), '5'.repeat(64)];
const ids = [bid, 'c'.repeat(64), 'd'.repeat(64)];
const links = markers.map((marker,i) => (i === 2 ? 'https://other.example/visit' : landing) + '?nostrads_creative=' + marker);
const creatives = links.map((link,i) => ({link, bidId:ids[i]}));
const combined = browserConfirmationSnippet(creatives);
assert.equal((combined.match(/<script>/g) ?? []).length, 1);
assert.equal(browserConfirmationSnippet([...creatives].reverse()), combined);
assert.equal(browserConfirmationSnippet([creatives[0],{link:links[1]}, {link:links[2]}]), combined);
assert.throws(() => browserConfirmationSnippet([creatives[0], creatives[0]]), /unique tracking link/);
assert.throws(() => browserConfirmationSnippet([{link:links[1]+'&nostrads_creative='+markers[0]}]), /marker/);
function visit(link) {
    const visits = [];
    vm.runInNewContext(combined.slice(8,-9), {
        URL, URLSearchParams, location:new URL(link),
        async fetch(url) { visits.push(url); }
    });
    return visits;
}
const suffixQuery = '&nostrads_offer=' + offer;
assert.deepEqual(visit(links[0]+suffixQuery), ['https://advertiser.example/nostrads/confirm/'+bid]);
assert.deepEqual(visit(links[1]+suffixQuery), ['https://advertiser.example/nostrads/confirm/'+markers[1]]);
assert.deepEqual(visit(links[2]+suffixQuery), ['https://other.example/nostrads/confirm/'+markers[2]]);
for (const link of [links[0], links[0]+suffixQuery+suffixQuery, links[0]+suffixQuery+'&nostrads_creative='+markers[0],
    links[2].replace('other.example','advertiser.example')+suffixQuery,
    landing+'?nostrads_creative='+('f'.repeat(64))+suffixQuery, landing+'?nostrads_offer='+offer]) {
    assert.deepEqual(visit(link), []);
}

const signedRequests = [];
let routeHandler;
const nodeEndpoint = confirmationSnippet('node', endpoint, bid, landing);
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

assert.equal(forwarded.options.method, 'POST');
assert.equal(forwarded.options.redirect, 'error');
assert.deepEqual(Object.keys(confirmation).sort(), ['bid_id', 'offer_id', 'timestamp']);

const pythonEndpoint = confirmationSnippet('python', endpoint, bid, landing);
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
flask.request = types.SimpleNamespace()
sys.modules['flask'] = flask
class App:
    def post(self, path):
        assert path == '/nostrads/confirm/' + data['bid']
        return lambda callback: callback
os.environ['${variable}'] = data['secret']
namespace = {'app': App()}
exec(data['source'], namespace)
flask.request.headers = {'Origin': 'https://unrelated.example'}
flask.request.is_json = True
flask.request.stream = BytesIO(json.dumps({'offer_id': data['offer']}).encode())
assert namespace['nostrads_click_endpoint_${suffix}']() == ('', 403)
flask.request.headers['Origin'] = 'https://advertiser.example'
assert namespace['nostrads_click_endpoint_${suffix}']() == ('', 204)
assert len(calls) == 1 and calls[0][0] == data['endpoint']
assert calls[0][1]['allow_redirects'] is False
body = calls[0][1]['json']
assert body['bid_id'] == data['bid'] and body['offer_id'] == data['offer']
message = 'nostrads-click\\n' + body['bid_id'] + '\\n' + body['offer_id'] + '\\n' + str(body['timestamp'])
assert calls[0][1]['headers']['X-NostrAds-Signature'] == hmac.new(bytes.fromhex(data['secret']), message.encode(), hashlib.sha256).hexdigest()
`], {input: JSON.stringify({source: pythonEndpoint, endpoint, bid, offer, secret}), encoding: 'utf8'});
assert.equal(exercised.status, 0, exercised.stderr);
const phpEndpoint = confirmationSnippet('php', endpoint, bid, landing);
assert(phpEndpoint.includes("hex2bin($secret)"));
for (const snippet of [nodeEndpoint, pythonEndpoint, phpEndpoint]) {
    assert(!snippet.includes(secret) && snippet.includes('NOSTRADS_CONFIRMATION_SECRET'));
    assert(snippet.includes(browserRequest.url.pathname));
    assert(snippet.includes(endpoint));
    assert(snippet.includes(browserRequest.url.origin));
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
$_SERVER['REQUEST_METHOD']='POST';
$_SERVER['HTTP_ORIGIN']='https://advertiser.example';
$_SERVER['CONTENT_TYPE']='application/json';
function file_get_contents($path, ...$args) {
    if ($path !== 'php://input') throw new \\RuntimeException('Expected JSON request');
    return json_encode(['offer_id'=>'${offer}']);
}
putenv('${variable}=${secret}');
${phpEndpoint.replace(/^<\?php/, '').replace(/\?>$/, '')}
if(count($captured)!==1) throw new \\RuntimeException('Confirmation missing');
[$url,$options]=$captured[0];
$body=json_decode($options[CURLOPT_POSTFIELDS],true);
$expected=hash_hmac('sha256',"nostrads-click\\n".$body['bid_id']."\\n".$body['offer_id']."\\n".$body['timestamp'],hex2bin('${secret}'));
if($url!=='${endpoint}' || $body['bid_id']!=='${bid}' || $body['offer_id']!=='${offer}' ||
    $options[CURLOPT_HTTPHEADER][1]!=='X-NostrAds-Signature: '.$expected) throw new \\RuntimeException('Invalid confirmation');
echo "PHP confirmation snippet runtime passed\\n";
`);
console.log('Click confirmation snippets passed: HTML submission, Node/Python signing, malformed input and secret isolation.');
