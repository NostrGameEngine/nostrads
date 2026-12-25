# Web & JavaScript

## Generate a placement

1. Open [Website owner](../#get-started) and enter your app’s public key. **Do not enter your private key.** The generator automatically checks the app’s Nostr profile for a Lightning address or LNURL. If it’s missing, publish an updated profile and select **Generate code for my website** to check again.
2. Choose the ad size and content type. You can select multiple languages and categories. Leave both fields empty to consider all ads.
3. If you want to filter ads by [moderator labels](moderation.html), open **Content moderation**.
4. Select **Generate code for my website** and paste the block into your page where you want the ad to appear.

If you select languages, an ad must list at least one of them. **Prefer selected categories** gives matching ads a higher score. Choose **Only selected categories** to hide ads that have none of the categories you selected.

## Example output

Here’s what the generator returns for a 256 × 256 image ad in Italian. Your snippet already includes your public key and a unique container ID.

```html
<div id="nostrads-7350c4bd619a8ef2"></div>

<script async src="https://nostr-ads.ngengine.org/{{loader}}"
        integrity="{{integrity}}"
        crossorigin="anonymous"
        data-target="nostrads-7350c4bd619a8ef2"
        data-app-key="YOUR_APP_NPUB"
        data-languages="it"
        data-size="256x256"
        data-content="images"></script>
```

The example uses `YOUR_APP_NPUB` in place of the public key. If your site uses a Content Security Policy, allow the loader host in `script-src` and `frame-src`.

## Self-host the client

From the repository root, run `./gradlew :nostrads-js:packJsClient` with Node.js and the project JDKs installed. Serve `nostrads-client.js`, `nostrads-worker.js` and `nostr-ads.css` from `nostrads-js/src` on the same origin as your page. The example uses a directory called `/ads`.

```html
<link rel="stylesheet" href="/ads/nostr-ads.css">
<div class="nostr-ddspace" style="width: 256px; height: 256px"></div>

<script src="/ads/nostrads-client.js"></script>
<script type="module">
  const dispose = await NostrAds({
    appKey: 'YOUR_APP_NPUB',
    worker: '/ads/nostrads-worker.js',
    relays: ['wss://relay.ngengine.org', 'wss://relay2.ngengine.org'],
    mimeTypes: ['text/plain', 'image/png', 'image/jpeg'],
    allowedImageOrigins: ['https://blossom.band', 'https://image.nostr.build']
  });
  window.addEventListener('pagehide', () => dispose(), {once: true});
</script>
```

Both network options are optional. Omit `relays` and `allowedImageOrigins` to use the [public defaults](network.html). In the example above, the client connects only to the two NGE relays and accepts images only from Blossom Band and its delivery host. The generated website snippet uses the hosted site's settings. For your own server lists, use the self-hosted client.

The class name is exactly `nostr-ddspace`. The client measures the visible box and observes new placements. Call `dispose()` when removing the view. Give the worker a same-origin URL. Use exact HTTPS origins in `allowedImageOrigins`, or use `[]` for text only. The client skips other image ads before it makes an offer. This setting leaves the landing URL unchanged.

Image servers must support CORS and serve the image directly. The browser omits cookies and the referrer and rejects redirects. Allow the chosen hosts in `connect-src` and `blob:` in `img-src`. An approved image server can still see the viewer’s IP address.

## Verify image bytes

For image ads hosted at a URL ending in a SHA-256 digest with an optional file extension, set `verifyImage: true` in the client or add `data-verify-image="true"` to the loader. The browser checks the downloaded bytes against the digest before rendering. The host must allow CORS. This option is separate from signed labels and defaults to off.

## If a placement stays empty

- Check that the container exists before the async script runs and has a nonzero width and height.
- Check the loader's integrity, the frame policy, the worker URL and WebSocket access to the configured relays.
- Try a square placement with no languages or categories selected. Some demo ads have no language or category tags.
- With moderation enabled, a demo bid also needs matching labels. Check the exact event ID and whether the same relays carry those labels.

## Performance labels

Before making an offer, the client can check the delegate’s [performance labels](protocol.html#performance-labels) for the creative and advertiser. Configure content moderation separately.
