// These functions expect validated NIP-AD inputs. Times are in seconds.
export const policy = {
    halfLifeHours: 3, historyHours: 48, bonusCap: 0.4, streakLimit: 4,
    marketPrior: 3, consistencyPenalty: 0.4, deviations: 2.5
};

export function decay(ageSeconds, hours = policy.halfLifeHours) {
    return 0.5 ** (ageSeconds / (3600 * hours));
}

// Aggregate one scope at a time: one creative address, or the whole advertiser.
// Each row holds a viewer's counts for one closed ten-minute interval.
// age = 0 means the most recent closed interval. Ignore open intervals.
export function summarize(rows, settings = policy) {
    const viewers = new Map();
    for (const row of rows) {
        if (row.age < 0 || row.age >= settings.historyHours * 6) continue;
        const weight = decay(row.age * 600, settings.halfLifeHours);
        const v = viewers.get(row.viewer) ?? {n: 0, c: 0, paid: 0, failed: 0};
        v.n += row.n * weight;
        v.c += row.c * weight;
        v.paid += row.paid * weight;
        v.failed += row.failed * weight;
        viewers.set(row.viewer, v);
    }
    const total = {n: 0, c: 0, paid: 0, failed: 0};
    for (const v of viewers.values()) {
        const cap = Math.min(1, 5 / v.n);
        total.n += Math.min(v.n, 5);
        total.c += cap * v.c;
        total.paid += cap * v.paid;
        total.failed += cap * v.failed;
    }
    return total;
}

function band(count) {
    const floors = [5000, 1000, 500, 250, 100, 50, 20];
    return floors.find(size => size <= count) ?? 0;
}

export function forecast({n, c, paid, failed}) {
    if (n < 20) return null;
    const conversion = (c + 1) / (n + 2);
    const settlement = (paid + 2) / (paid + failed + 4);
    let score = Math.floor(10000 * conversion * settlement);
    if (paid > 0) score = Math.max(1, score);
    return {score, sample: band(n)};
}

// Only compare a prediction already cached before the next report was issued.
// Count a given advertiser and interval once. Unknown settlements stay unknown.
export function outcome(rows) {
    const known = rows.filter(row => row.age === 0)
        .map(row => ({...row, n: row.n - row.c + row.paid + row.failed}))
        .filter(row => row.n > 0);
    const {n, paid} = summarize(known);
    if (n < 20) return null;
    return {score: Math.min(10000, Math.floor(10000 * paid / n)), sample: band(n)};
}

function median(values) {
    values.sort((a, b) => a - b);
    const middle = Math.floor(values.length / 2);
    if (values.length % 2) return values[middle];
    return (values[middle - 1] + values[middle]) / 2;
}

function yieldRatio(report, priceRatio) {
    return Math.min(100, priceRatio) * report.score / 10000;
}

// Pass the eligible bids of ONE placement, with expired labels removed.
export function reference(bids, settings = policy) {
    const groups = new Map();
    for (const bid of bids) {
        if (!bid.creative || bid.creative.sample < 50 || bid.d > 5) continue;
        const group = groups.get(bid.delegate) ?? [];
        group.push(yieldRatio(bid.creative, bid.price / bid.floor));
        groups.set(bid.delegate, group);
    }
    const count = groups.size;
    if (count < 3) return 0.1;
    const typical = median(Array.from(groups.values(), median));
    const market = Math.min(0.5, Math.max(0.02, typical));
    const prior = settings.marketPrior;
    return (prior * 0.1 + count * market) / (prior + count);
}

export function evidence(report, priceRatio, benchmark) {
    if (!report) return 0;
    const value = yieldRatio(report, priceRatio);
    const confidence = report.sample / (report.sample + 50);
    return confidence * (value - benchmark) / (value + benchmark);
}

export function emptyHistory() {
    return {attempts: 0, misses: 0, comparisons: 0, error: 0};
}

// Advance the local counters before adding new observations or reading trust.
export function ageHistory(history, seconds) {
    const factor = seconds >= 48 * 3600 ? 0 : decay(seconds, 6);
    for (const key of Object.keys(history)) history[key] *= factor;
}

export function reservation(history, result) {
    history.attempts++;
    if (result === 'timeout') history.misses++;
    if (result === 'declined') history.misses += 0.25;
}

export function compare(history, prediction, actual) {
    if (!prediction || !actual) return;
    const p = prediction.score / 10000;
    const observed = actual.score / 10000;
    const size = Math.min(prediction.sample, actual.sample);
    const weight = size / (size + 50);
    const noise = p * (1 - p) * (1 / prediction.sample + 1 / actual.sample);
    history.comparisons += weight;
    history.error += weight * Math.max(0, (p - observed) ** 2 - noise);
}

export function reliability(history, settings = policy) {
    const availability = 1 - 0.8 * history.misses / (4 + history.attempts);
    const consistency = 1 - settings.consistencyPenalty * history.error / (3 + history.comparisons);
    return availability * consistency;
}

function exhausted(report) {
    return report && report.sample >= 5000 && report.score === 0;
}

// Work within a single placement and work tier. The normal leader is still
// eligible when no competitive alternative from another delegate exists.
export function diversify(sorted, streak, settings = policy) {
    const leader = sorted[0];
    if (!leader || leader.delegate !== streak.delegate || streak.count < settings.streakLimit) return sorted;
    const alternative = sorted.find(bid => bid.delegate !== leader.delegate &&
        bid.rank >= 0.3 * leader.rank && bid.creative?.score > 0 && (bid.d ?? 0) === 0 && (bid.trust ?? 1) >= 0.85);
    if (!alternative) return sorted;
    return [alternative, ...sorted.filter(bid => bid !== alternative)];
}

// a,b,d are the decayed local balances for advertiser, creative and delegate.
// rotation is the sum of the three short timers. work is 1, 0.9, 0.4 or 0.36.
export function priority(bid, benchmark, trust, settings = policy) {
    const {creative, advertiser, price, floor, a = 0, b = 0, d = 0, rotation = 0, work = 1} = bid;
    if (Math.max(a, b, d) > 5 || bid.declined) return 0;
    const c = evidence(creative, price / floor, benchmark);
    const author = evidence(advertiser, 1, 0.1);
    if (exhausted(creative) || (exhausted(advertiser) && c <= 0)) return 0;
    const change = 0.8 * (0.7 * c + 0.3 * author);
    const bonus = (settings.bonusCap / 0.8) * change * trust / (1 + d);
    const report = 1 + (change > 0 ? bonus : change);
    return work * report * trust / (1 + a + b + d + rotation);
}

export function rank(bid, benchmark, trust, settings = policy) {
    const amount = Math.log(1 + Math.min(bid.price, 1000000));
    const placement = (bid.fit ?? 1) * (bid.aspect ?? 1) * (bid.category ?? 1);
    return amount * placement * priority(bid, benchmark, trust, settings);
}

// Use the last hour of completed windows of the same revision, excluding
// the viewer from the peer group. No challenge for an ungated creative.
export function difficulty(own, peers, settings = policy) {
    if (own.n < 5 || peers.n < 20 || peers.keys < 5) return 0;
    const a = (own.c + 1) / (own.n + 2);
    const b = (peers.c + 1) / (peers.n + 2);
    const error = Math.sqrt(a * (1 - a) / (own.n + 2) + b * (1 - b) / (peers.n + 2));
    const gap = b - a - settings.deviations * error;
    if (gap <= 0) return 0;
    return Math.min(12, 6 + Math.floor(10 * gap));
}
