const tag = (event, key) => event.tags?.find((item) => item[0] === key)?.[1];

export function newCampaignId() {
    const bytes = crypto.getRandomValues(new Uint8Array(32));
    return Array.from(bytes, (byte) => byte.toString(16).padStart(2, '0')).join('');
}

export function campaignName(description) {
    // Keep the public name short without splitting a surrogate pair.
    return (description?.trim() || 'Untitled campaign').slice(0, 80).replace(/[\uD800-\uDBFF]$/, '').trimEnd();
}

export function campaignIdentity(event, description) {
    const campaign = event.tags?.find((entry) => entry[0] === 'campaign');
    if (/^[0-9a-f]{64}$/.test(campaign?.[1]) && typeof campaign[2] === 'string' && campaign[2].trim()) {
        return { id: campaign[1], name: campaignName(campaign[2]) };
    }
    // The first creative of an existing campaign can stay exactly as signed.
    return { id: event.id, name: campaignName(description) };
}

function creative(event, live) {
    const content = JSON.parse(event.content);
    const expiry = Number(tag(event, 'expiration')) || 0;
    return {
        event,
        content,
        live,
        status: tag(event,'k') === 'click'
            ? 'upgrade' : expiry && expiry * 1000 <= Date.now() ? 'expired' : live ? 'published' : 'local',
        expiry,
        format: tag(event, 'm')?.startsWith('image/') ? 'image' : 'text',
        size: tag(event, 's') || '—',
        title: content.description || 'Untitled creative',
        campaign: campaignIdentity(event, content.description),
    };
}

export function groupCampaigns(author, saved, live) {
    const byId = new Map();
    function collect(event, published) {
        if (event?.pubkey !== author || event.kind !== 30100 || !event.id) return;
        try {
            byId.set(event.id, creative(event, published));
        } catch {
            // A malformed bid must not hide the rest of the advertiser's campaigns.
        }
    }
    for (const event of saved) collect(event, false);
    for (const event of live) collect(event, true);

    const groups = new Map();
    const items = [...byId.values()].sort(
        (a, b) => b.event.created_at - a.event.created_at || a.event.id.localeCompare(b.event.id)
    );
    const coordinates = new Set();
    for (const item of items) {
        const d = tag(item.event,'d');
        if (d && coordinates.has(d)) continue;
        if (d) coordinates.add(d);
        const { id, name } = item.campaign;
        if (!groups.has(id)) groups.set(id, { id, name, creatives: [] });
        groups.get(id).creatives.push(item);
    }
    return [...groups.values()];
}

export function campaignStatus(items) {
    if (items.some(item => item.status === 'upgrade')) return 'upgrade';
    if (items.some((item) => item.status === 'published')) return 'published';
    if (items.some(item => item.status === 'paused')) return 'paused';
    if (items.some(item => item.status === 'draft')) return 'draft';
    if (items.some((item) => item.status === 'local')) return 'local';
    return 'expired';
}

export function openCreative(event, mode, live = false) {
    const params = new URLSearchParams({ [mode]: encodeURIComponent(JSON.stringify(event)) });
    if (live) params.set('isLive', 'true');
    location.hash = `edit?${params}`;
}
