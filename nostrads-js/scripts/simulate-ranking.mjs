// Offline comparison. No network, wallet or relay credentials. All arms get the same
// synthetic background traffic. The placement sees reports, never the hidden truth.
import {strict as assert} from 'node:assert';
import {
    ageHistory, compare, decay, difficulty, diversify, emptyHistory, forecast,
    policy, rank, reference, reliability, reservation, summarize
} from './ranking.mjs';

const trials = Number(process.argv[2] ?? 64);
const seed = Number(process.argv[3] ?? 202701);
if (!Number.isSafeInteger(trials) || trials < 1 || !Number.isSafeInteger(seed)) throw Error('Expected [trials] [seed]');
function random(seed) {
    let state = seed >>> 0;
    return () => {
        state = (Math.imul(1664525, state) + 1013904223) >>> 0;
        return state / 4294967296;
    };
}

function binomial(n, rate, rand) {
    let hits = 0;
    for (let i = 0; i < n; i++) if (rand() < rate) hits++;
    return hits;
}

const baseline = {...policy, historyHours: 1, halfLifeHours: Infinity,
    bonusCap: 0.8, legacy: true, deviations: 2, streakLimit: Infinity};
const profiles = {
    original: baseline, adaptive: policy,
    short: {...policy, halfLifeHours: 1}, long: {...policy, halfLifeHours: 6},
    noRotation: {...policy, streakLimit:Infinity}, light: {...policy, streakLimit:7}, strong: {...policy, streakLimit:2},
    fixed: {...policy, fixed: true}, uncapped: {...policy, bonusCap: 0.8},
    noTrust: {...policy, ignoreTrust: true}
};

const cases = {
    honest: {},
    sparse: {traffic: 2}, verySparse: {traffic: 1},
    lowValue: {conversion:0.025, price:6000},
    highValue: {conversion:0.97, price:10000},
    rare: {traffic: 150, conversion: 0.012, price: 60000},
    neverConfirms: {conversion: 0, price: 6000},
    failsPayments: {settles: 0, price: 6000},
    stopsThenRecovers: {changes: true},
    delayed: {changes:true, delay:72},
    withheld: {settles:0, hide:true},
    unavailable: {timeout: 0.65},
    frequentRefusal: {decline: 0.8},
    inflated: {forecast: 1, conversion: 0.03},
    consistentLie: {forecast: 1, outcome: 1, settles: 0},
    indistinguishable: {forecast: 1, outcome: 1, settles: 1, conversion: 1},
    extremeClaim: {forecast: 1, outcome: 1, settles: 0, price: 1000000}
};

// Each time step has independent background viewers. Grouping by cohort is
// equivalent to individual rows because no background key exceeds the cap.
// The two control creatives belong to independent advertisers and delegates.
function market(test, seed) {
    const rand = random(seed);
    const candidates = [
        {conversion: 0.45, price: 1000}, {conversion: 0.28, price: 1100},
        {conversion: 0.7, price: 1200, ...test}
    ];
    return candidates.map((ad, delegate) => {
        const n = ad.traffic ?? test.traffic ?? 35;
        const traffic = [];
        for (let t = 0; t < 72 * 6; t++) {
            const conversion = ad.changes && t >= 24 * 6 && t < 48 * 6 ? 0 : ad.conversion;
            const c = binomial(n, conversion, rand);
            const paid = ad.settles === 0 ? 0 : c;
            // Draw a local result for each candidate even if another will be selected.
            const response = rand();
            const status = response < (ad.timeout ?? 0) ? 'timeout' :
                response < (ad.decline ?? 0) ? 'declined' : 'accepted';
            const localPaid = rand() < conversion * (ad.settles ?? 1);
            traffic.push({n, c, paid, failed:c - paid, status, localPaid});
        }
        return {...ad, delegate, floor: 1000, traffic};
    });
}

function run(streams, settings) {
    const bids = streams.map(ad => ({...ad, history: emptyHistory(), totals: {},
        d: 0, creative: null, advertiser: null, declined: false}));
    const decayStep = decay(600, settings.halfLifeHours);
    const maxAge = settings.historyHours * 6;
    const streak = {count:0};
    const shares = [0, 0, 0];
    let earned = 0, attempts = 0, rejected = 0, noData = 0, visible = 0;
    for (let t = 0; t < streams[0].traffic.length; t++) {
        for (const bid of bids) {
            ageHistory(bid.history, 600);
            bid.d = Math.max(0, bid.d - 2);

            const deadline = t - 1 - (bid.delay ?? 0);
            const last = bid.traffic[deadline];
            if (!last) continue;
            const old = bid.traffic[deadline - maxAge];
            for (const key of ['n','c','paid','failed']) {
                // Add only mature outcomes. Remove the decayed tail at the retention boundary.
                bid.totals[key] = (bid.totals[key] ?? 0) * decayStep + last[key]
                    - (old?.[key] ?? 0) * decayStep ** maxAge;
            }
            const actual = last.n < 20 ? null : {
                score: Math.floor(10000 * (bid.outcome ?? last.paid / last.n)),
                sample: forecast(last).sample
            };
            const next = forecast(bid.totals);
            if (settings.legacy && next) next.score = Math.floor(10000 *
                ((bid.totals.c + 1)/(bid.totals.n + 2)) *
                ((bid.totals.paid + 2)/(bid.totals.paid + bid.totals.failed + 4)));
            if (bid.hide) {bid.creative = bid.advertiser = null; continue;}
            if (next && bid.forecast != null) next.score = 10000 * bid.forecast;
            if (next) compare(bid.history, bid.advertiser, actual);
            bid.creative = bid.advertiser = next;
        }
        if (!bids[2].creative) noData++;
        const benchmark = settings.legacy || settings.fixed ? 0.1 : reference(bids, settings);
        for (const bid of bids) {
            const trust = settings.legacy || settings.ignoreTrust ? 1 : reliability(bid.history, settings);
            bid.trust = trust;
            bid.rank = rank(bid, benchmark, trust, settings);
        }
        // One local opportunity every ten minutes. Short rotation has already elapsed.
        const sorted = [...bids].sort((a,b) => b.rank - a.rank);
        for (const bid of diversify(sorted, streak, settings).slice(0,2)) {
            if (bid.rank <= 0) break;
            attempts++;
            const {status, localPaid} = bid.traffic[t];
            reservation(bid.history, status);
            if (status === 'timeout') bid.d = Math.min(10, bid.d + 2);
            if (status !== 'accepted') { rejected++; continue; }
            visible++;
            streak.count = bid.delegate === streak.delegate ? streak.count + 1 : 1;
            streak.delegate = bid.delegate;
            if (bid.delegate === 2) shares[Math.floor(t / 144)]++;
            if (localPaid) earned += bid.price;
            break;
        }
    }
    const percent = v => 100 * v / 432;
    return {selected: percent(shares[0]+shares[1]+shares[2]), day1: shares[0]/1.44,
        day2: shares[1]/1.44, day3: shares[2]/1.44, msats:earned/432,
        missed:percent(rejected), unscored:percent(noData), attempts, visible};
}

// Two identical observable streams must get identical treatment even when the
// hidden payment success differs. Use a fixed number of draws for every step.
const stats = {};
for (const [name, scenario] of Object.entries(cases)) {
    const accum = {};
    for (let i = 0; i < trials; i++) {
        const streams = market(scenario, seed + i * 65537);
        for (const [profile, settings] of Object.entries(profiles)) {
            const results = run(streams, settings);
            const total = accum[profile] ??= {};
            for (const [key,x] of Object.entries(results)) total[key] = (total[key] ?? 0) + x / trials;
        }
    }
    stats[name] = accum;
}

const round = value => Number(value.toFixed(2));
const table = Object.entries(stats).map(([scenario,r]) => ({
    scenario, oldShare:round(r.original.selected), share:round(r.adaptive.selected),
    day1:round(r.adaptive.day1), day2:round(r.adaptive.day2), day3:round(r.adaptive.day3),
    oldMsats:round(r.original.msats), msats:round(r.adaptive.msats),
    oldMiss:round(r.original.missed), miss:round(r.adaptive.missed),
    oldNoData:round(r.original.unscored), noData:round(r.adaptive.unscored)
}));
console.log('Trials per scenario:',trials,'Seed:',seed,'Each trial has 432 opportunities.');
console.table(table);
console.log('Challenger share of all placement opportunities, by policy');
console.table(['consistentLie','extremeClaim','inflated','honest','rare'].map(scenario => ({
    scenario,...Object.fromEntries(Object.entries(stats[scenario]).map(([key,row])=>[key,round(row.selected)]))
})));
console.log('Mean simulated publisher msats per opportunity, by policy');
console.table(Object.entries(stats).map(([scenario,results]) => ({
    scenario,...Object.fromEntries(Object.entries(results).map(([key,row])=>[key,round(row.msats)]))
})));
for (const profile of Object.keys(profiles)) {
    assert.equal(stats.consistentLie[profile].selected,stats.indistinguishable[profile].selected);
}
assert(stats.inflated.adaptive.selected < stats.inflated.original.selected);
assert(stats.sparse.adaptive.unscored < stats.sparse.original.unscored);
assert(stats.unavailable.adaptive.missed < stats.unavailable.original.missed);

// One mature hour. Each peer group has 20 honest keys with 5 observations each.
// The tested viewer is always excluded from its own comparison group.
const pow = [];
for (const rate of [0.01,0.2,0.5,0.8]) {
    const rand = random(seed);
    const runs = 20000;
    const viewers = Array.from({length: runs}, () => ({
        c: binomial(20, rate, rand), peer: binomial(100, rate, rand)
    }));
    for (const deviations of [2,2.5,3]) {
        let falseAlarm = 0, detected = 0, rotates = 0;
        for (const sample of viewers) {
            const peers = {n:100, c:sample.peer, keys:20};
            const bits = (n,c) => difficulty({n,c},peers,{...policy,deviations});
            if (bits(20,sample.c)) falseAlarm++;
            if (bits(20,0)) detected++;
            if (bits(1,0)) rotates++;
        }
        pow.push({rate,deviations, honestChallenged:round(100*falseAlarm/runs),
            zeroChallenged:round(100*detected/runs), rotatingChallenged:round(100*rotates/runs)});
    }
}
console.table(pow);
const sample = Array.from({length:100}, (_,i)=>({viewer:i,age:0,n:1,c:1,paid:1,failed:0}));
for (const count of [1,10,100]) {
    const added = Array.from({length:count}, (_,i)=>({viewer:100+i,age:0,n:100,c:0,paid:0,failed:0}));
    console.log(count,'additional distinct keys each with 100 unconfirmed requests, score:',forecast(summarize([...sample,...added])).score);
}

// Feedback loop. Only the selected creative receives this placement's traffic.
// Each round represents a cohort of 40 distinct viewers with the same ranking.
// The delegate reports only after the conversion deadline. The client sees no
// individual settlement data. One campaign stops confirming on day two.
function feedback(seed, settings, background, wait) {
    const rand = random(seed);
    const streak = {count:0};
    const bids = [1000,1100,1200].map((price, delegate) => ({
        price, delegate, floor:1000, history:emptyHistory(), totals:{}, traffic:[],
        creative:null, advertiser:null, issued:-Infinity
    }));
    const byDay = [0,0,0,0];
    const factor = decay(600, settings.halfLifeHours);
    const horizon = settings.historyHours * 6;
    for (let t = 0; t < 144 * byDay.length; t++) {
        const day = Math.floor(t/144);
        for (const bid of bids) {
            ageHistory(bid.history,600);
            const end = t - wait - 1;
            const latest = bid.traffic[end];
            if (latest) {
                const oldest = bid.traffic[end - horizon];
                for (const key of ['n','c','paid','failed']) {
                    bid.totals[key] = (bid.totals[key] ?? 0)*factor + latest[key]
                        - (oldest?.[key] ?? 0) * factor**horizon;
                }
                const next = forecast(bid.totals);
                if (next) {
                    if (bid.issued === t-1 && latest.n >= 20) {
                        compare(bid.history, bid.advertiser, {
                            score:Math.floor(10000*latest.paid/latest.n), sample:forecast(latest).sample
                        });
                    }
                    bid.creative = bid.advertiser = next;
                    bid.issued = t;
                } else if (bid.issued <= t - 2) {
                    bid.creative = bid.advertiser = null;
                }
            }
        }
        const benchmark = settings.legacy ? 0.1 : reference(bids,settings);
        for (const bid of bids) {
            bid.trust = settings.legacy ? 1 : reliability(bid.history,settings);
            bid.rank = rank(bid,benchmark,bid.trust,settings);
        }
        const sorted = [...bids].sort((a,b) => b.rank - a.rank);
        const chosen = diversify(sorted,streak,settings)[0];
        streak.count = chosen.delegate === streak.delegate ? streak.count + 1 : 1;
        streak.delegate = chosen.delegate;
        reservation(chosen.history,'accepted');
        if (chosen.delegate === 2) byDay[day]++;
        for (const bid of bids) {
            const rate = [0.45,0.28,day === 1 ? 0 : 0.7][bid.delegate];
            const n = background + (chosen === bid ? 40 : 0);
            const c = binomial(n,rate,rand);
            bid.traffic.push({n,c,paid:c,failed:0});
        }
    }
    return byDay;
}

const loops = [];
for (const background of [0,2]) {
    for (const wait of [0,144]) {
        for (const [name,settings] of Object.entries({original:baseline,adaptive:policy})) {
            const totals = [0,0,0,0];
            for (let i=0; i<trials; i++) {
                const days = feedback(seed + i*65537,settings,background,wait);
                days.forEach((value,k) => totals[k] += value);
            }
            const [day1, day2, day3, day4] = totals.map(v => round(100*v/(trials*144)));
            loops.push({background,waitHours:wait/6,name,day1,day2,day3,day4});
        }
    }
}
console.log('Feedback loop: share of the campaign that stops confirming on day two');
console.table(loops);
