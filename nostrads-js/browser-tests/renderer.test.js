import Renderer, {safeImageUrl, safeLinkUrl} from '../src/console/ad-render.js';

function assert(condition, message) {
    if (!condition) throw new Error(message);
}

try {
    const element = document.querySelector('#ad');
    let successes = 0;
    let errors = 0;
    const payload = '<img src=x onerror="window.__nostradsXss=true">';
    const disposers = Renderer.render(
        element,
        {
            mimeType: 'text/plain',
            payload,
            link: 'https://example.com/offer',
            description: '<script>window.__nostradsXss=true</script>',
            actionType: 'interaction',
            callToAction: 'Open'
        },
        () => successes++,
        () => errors++
    );

    assert(successes === 0, 'rendering a text ad requested payment');
    assert(errors === 0, 'safe ad produced a rendering error');
    assert(element.textContent.includes(payload), 'payload was not rendered as text');
    assert(!element.querySelector('img') && !element.querySelector('script'), 'untrusted text became executable DOM');
    assert(window.__nostradsXss !== true, 'untrusted ad content executed');
    assert(Array.isArray(disposers), 'renderer did not return disposers');

    assert(safeLinkUrl('javascript:alert(1)') === null, 'javascript link was accepted');
    assert(safeLinkUrl('https://user:password@example.com/') === null, 'credentialed link was accepted');
    assert(safeLinkUrl('https://example.com/path')?.startsWith('https://'), 'safe HTTPS link was rejected');
    assert(safeImageUrl('data:image/svg+xml,<svg/>') === null, 'data image was accepted');
    assert(safeImageUrl('//evil.example/image.png') === null, 'protocol-relative cross-origin image was accepted');
    assert(safeImageUrl('https://evil.example/image.png') === null, 'unapproved cross-origin image was accepted');
    assert(
        safeImageUrl('https://cdn.example/image.png', ['https://cdn.example'])?.startsWith('https://cdn.example/'),
        'explicitly approved image origin was rejected'
    );

    let unsafeErrors = 0;
    Renderer.render(
        document.createElement('div'),
        {
            mimeType: 'text/plain',
            payload: 'unsafe',
            link: 'javascript:alert(1)',
            description: '',
            actionType: 'interaction',
            callToAction: ''
        },
        () => { throw new Error('unsafe ad was confirmed'); },
        () => unsafeErrors++
    );
    assert(unsafeErrors === 1, 'unsafe link was not rejected');

    const imageElement = document.createElement('div');
    document.body.appendChild(imageElement);
    let imageSuccesses = 0;
    let imageErrors = 0;
    Renderer.render(
        imageElement,
        {
            mimeType: 'image/png',
            payload: '/browser-tests/test-image.svg',
            link: 'https://example.com/image-offer',
            description: 'Loaded image',
            actionType: 'interaction',
            callToAction: 'Open image'
        },
        () => {
            imageSuccesses++;

        },
        () => imageErrors++
    );
    assert(imageSuccesses === 0, 'image click was confirmed before loading');
    for (let i = 0; i < 100 && !imageElement.style.backgroundImage.includes('test-image.svg'); i++) {
        await new Promise(resolve => setTimeout(resolve, 20));
    }
    assert(imageSuccesses === 0, 'loading an image requested payment');
    assert(imageErrors === 0, 'safe image produced a rendering error');
    assert(imageElement.style.backgroundImage.includes('test-image.svg'), 'loaded image was not rendered');

    // Synthetic clicks must not authorize a payment, even after the ad renders.
    let clickSuccesses = 0;
    let opened = 0;
    const originalOpen = window.open;
    window.open = () => { opened++; };
    const clickElement = document.createElement('div');
    document.body.appendChild(clickElement);
    const clickDisposers = Renderer.render(clickElement, {
        mimeType:'text/plain', payload:'Click test', link:'https://example.com', actionType:'interaction'
    }, () => clickSuccesses++, error => { throw new Error(error); });
    clickElement.click();
    clickElement.dispatchEvent(new MouseEvent('click', {bubbles:true}));
    clickElement.dispatchEvent(new KeyboardEvent('keydown', {key:'Enter', bubbles:true}));
    assert(clickSuccesses === 0 && opened === 0, 'synthetic activation confirmed or opened an ad');
    clickDisposers.forEach(dispose => dispose());
    assert(!clickElement.hasAttribute('tabindex') && !clickElement.hasAttribute('role'), 'disposal changed host accessibility');
    window.open = originalOpen;

    // A retired slot must not confirm an image that finishes loading later.
    let retiredSuccesses = 0;
    const retired = Renderer.render(document.createElement('div'), {
        mimeType:'image/png', payload:'/browser-tests/test-image.svg', link:'https://example.com', actionType:'interaction'
    }, () => retiredSuccesses++, () => {});
    retired.forEach(dispose => dispose());
    await new Promise(resolve => setTimeout(resolve, 30));
    assert(retiredSuccesses === 0, 'retired image confirmed a stale click');

    document.body.dataset.testStatus = 'passed';
} catch (error) {
    document.body.dataset.testStatus = 'failed';
    document.body.dataset.testError = String(error?.stack || error);
}
