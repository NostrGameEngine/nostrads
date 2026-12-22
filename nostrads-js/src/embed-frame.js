import {adSizes, adContent, isAdCategory, isAdLanguage, isAppKey, websiteOptions} from './website-options.js?v=3';

const params = new URLSearchParams(location.search);
const appKey = params.get('appKey') ?? '';
const moderatorKey = params.get('moderatorKey') ?? '';
const rules = params.has('moderatorRules') ? params.get('moderatorRules').split(',') : null;
const size = params.get('size');
const content = params.get('content');
const languages = params.has('languages') ? params.get('languages').split(',') : [];
const category = params.has('categories') ? params.get('categories').split(',') : [];
const requireCategory = params.get('requireCategory') === 'true';
const network = params.get('network') ?? 'production';
const slot = document.querySelector('#website-ad');

try {
    if (!languages.every(isAdLanguage)) throw new Error('Invalid ad language');
    if (!category.every(isAdCategory) || (requireCategory && !category.length)) throw new Error('Invalid ad categories');
    if ((network !== 'demo' && !isAppKey(appKey)) || (moderatorKey && !isAppKey(moderatorKey)) || !adSizes.includes(size) || !Object.hasOwn(adContent, content)) {
        throw new Error('Invalid ad settings');
    }
    if ((params.has('moderatorKey') || rules) && (!moderatorKey || !rules)) throw new Error('Incomplete moderation settings');
    if (network === 'demo') slot.querySelector('span').textContent = 'Waiting for a demo ad in this format…';
    const options = await websiteOptions(network);
    // Use the same build as the client, even when the previous worker is still cached.
    const worker = new URL('./nostrads-worker.js', import.meta.url);
    worker.search = new URL(import.meta.url).search;
    const dispose = await NostrAds({
        ...options,
        appKey: options.appKey ?? appKey,
        moderatorKey,
        moderatorRules: moderatorKey ? rules : undefined,
        verifyImage: params.get('verifyImage') === 'true',
        mimeTypes: adContent[content],
        languages,
        category,
        requireCategory,
        worker: worker.href
    });
    window.addEventListener('pagehide', () => dispose(), {once: true});
} catch (_) {
    slot.textContent = 'Ad unavailable';
}
