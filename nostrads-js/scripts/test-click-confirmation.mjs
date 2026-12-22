import assert from 'node:assert/strict';
import {createHmac} from 'node:crypto';
import {EventEmitter} from 'node:events';
import {createRequire} from 'node:module';
import {spawnSync} from 'node:child_process';
import {mkdir, writeFile} from 'node:fs/promises';
import vm from 'node:vm';
import {confirmationEndpoint, confirmationSnippet} from '../src/console/components/click-confirmation.js';

const endpoint = 'https://delegate.example/v1/confirm';
const bid = 'a'.repeat(64), offer = 'b'.repeat(64), secret = '01'.repeat(32);
assert.equal(confirmationEndpoint({'nostrads:click_confirmation': {version: 1, url: endpoint}}), endpoint);
for (const url of ['http://delegate.example/v1/confirm', endpoint + '?secret=bad', endpoint + '#bad', 'https://user:password@delegate.example/v1/confirm']) {
    assert.equal(confirmationEndpoint({'nostrads:click_confirmation': {version: 1, url}}), null);
}
assert.equal(confirmationEndpoint({'nostrads:click_confirmation': {version: 2, url: endpoint}}), null);
const requests = [];
let middleware;
const node = confirmationSnippet('node', endpoint, bid, 'https://advertiser.example/landing?existing=1#section');
vm.runInNewContext(node, {
    app: {use(callback) { middleware = callback; }},
    require: createRequire(import.meta.url), process: {env: {NOSTRADS_CONFIRMATION_SECRET: secret}},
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
    .update(`nostrads-click-v1\n${bid}\n${offer}\n${body.timestamp}`).digest('hex'));
assert(!JSON.stringify(requests).includes(secret), 'secret leaked into the confirmation request');
for (const input of [undefined, 'invalid', [offer]]) {
    const ignored = new EventEmitter(); ignored.statusCode = 200;
    middleware({method: 'GET', path: '/landing', query: {nostrads_offer: input}}, ignored, () => {});
    ignored.emit('finish');
}
assert.equal(requests.length, 1, 'malformed offer ID triggered a confirmation');
const python = confirmationSnippet('python', endpoint, bid, 'https://advertiser.example/landing');
const checked = spawnSync('python3', ['-c', 'import ast,sys; ast.parse(sys.stdin.read())'], {input: python, encoding: 'utf8'});
assert.equal(checked.status, 0, checked.stderr);
const exercised = spawnSync('python3', ['-c', `
import hashlib, hmac, json, os, sys, types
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
flask.request = types.SimpleNamespace(method='GET', path='/landing', args={'nostrads_offer': data['offer']})
sys.modules['flask'] = flask
class App:
    def after_request(self, callback):
        return callback
os.environ['NOSTRADS_CONFIRMATION_SECRET'] = data['secret']
namespace = {'app': App()}
exec(data['source'], namespace)
response = types.SimpleNamespace(status_code=200)
assert namespace['confirm_nostrads_click'](response) is response
assert len(calls) == 1
url, options = calls[0]
body = options['json']
assert url == data['endpoint'] and body['bid_id'] == data['bid'] and body['offer_id'] == data['offer']
message = 'nostrads-click-v1\\n' + body['bid_id'] + '\\n' + body['offer_id'] + '\\n' + str(body['timestamp'])
expected = hmac.new(bytes.fromhex(data['secret']), message.encode(), hashlib.sha256).hexdigest()
assert options['headers']['X-NostrAds-Signature'] == expected
assert options['allow_redirects'] is False
flask.request.method = 'POST'
namespace['confirm_nostrads_click'](response)
assert len(calls) == 1
`], {input: JSON.stringify({source: python, endpoint, bid, offer, secret}), encoding: 'utf8'});
assert.equal(exercised.status, 0, exercised.stderr);
const php = confirmationSnippet('php', endpoint, bid, 'https://advertiser.example/landing');
assert(php.includes("hex2bin($secret)"));
for (const snippet of [node, python, php]) {
    assert(!snippet.includes(secret), 'generated code embeds a credential');
    assert(snippet.includes('NOSTRADS_CONFIRMATION_SECRET'));
    assert(snippet.includes('nostrads_offer'));
    assert(snippet.includes(bid));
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
$_SERVER['REQUEST_METHOD']='GET';
putenv('NOSTRADS_CONFIRMATION_SECRET=${secret}');
${php.replace(/^<\?php/, '').replace(/\?>$/, '')}
if(count($captured)!==1) throw new \\RuntimeException('Confirmation missing');
[$url,$options]=$captured[0];
$body=json_decode($options[CURLOPT_POSTFIELDS],true);
$expected=hash_hmac('sha256',"nostrads-click-v1\\n".$body['bid_id']."\\n".$body['offer_id']."\\n".$body['timestamp'],hex2bin('${secret}'));
if($url!=='${endpoint}' || $body['bid_id']!=='${bid}' || $body['offer_id']!=='${offer}' ||
    $options[CURLOPT_HTTPHEADER][1]!=='X-NostrAds-Signature: '.$expected) throw new \\RuntimeException('Invalid confirmation');
echo "PHP confirmation snippet runtime passed\\n";
`);
console.log('Click confirmation snippets passed: capability checks, Node/Python requests and HMAC, malformed input, secret isolation.');
