import assert from 'node:assert/strict';
import test from 'node:test';
import {summarize, forecast, outcome, reference, priority, rank, difficulty,
    emptyHistory, ageHistory, compare, reliability, reservation, diversify} from './ranking.mjs';

test('the SQL fixture and JS agree on decay, open intervals and unknown payments', () => {
    const rows = [];
    for (let i = 0; i < 40; i++) {
        for (const age of [18, -6, 288]) {
            rows.push({age, viewer: i, n:1, c:1, paid:1, failed:0});
        }
    }
    for (let i = 0; i < 25; i++) {
        rows.push({age:0, viewer:40+i, n:1, c:Number(i >= 10), paid:Number(i >= 10 && i < 20), failed:0});
    }
    assert.deepEqual(summarize(rows), {n:45, c:35, paid:30, failed:0});
    assert.deepEqual(forecast(summarize(rows)), {score:7209, sample:20});
    assert.deepEqual(outcome(rows), {score:5000, sample:20});
    assert.equal(outcome(rows.slice(0,-6)), null);
    assert.deepEqual(forecast({n:100,c:40,paid:38,failed:2}),{score:3654,sample:100});
    assert.equal(forecast({n:100000,c:1,paid:1,failed:0}).score,1);
});

test('one delegate cannot multiply its vote by adding more creatives', () => {
    const make = (delegate,score) => ({delegate, creative:{score,sample:100}, price:1000, floor:1000});
    const honest = [make('one',2000), make('two',2000)];
    const offers = [...honest, ...Array(25).fill(make('three',10000))];
    assert.equal(reference(honest),0.1);
    assert(Math.abs(reference(offers)-0.15)<1e-10);
    assert.equal(priority(make('one',0),0.1,1)>0,true);
    assert.equal(priority({...make('one',0),creative:{sample:5000,score:0}},0.1,1),0);
    assert(rank(offers[2],0.15,1)>rank(offers[0],0.15,1));
});

test('reservation failures, delayed reporting and recovery require no app receipt', () => {
    const history = emptyHistory();
    reservation(history,'timeout');
    assert.equal(reliability(history),0.84);
    reservation(history,'accepted');
    assert(reliability(history)>0.84);
    const before = reliability(history);
    compare(history,{score:9900,sample:100},null);
    assert.equal(reliability(history), before);
    compare(history,{score:9900,sample:100},{score:0,sample:100});
    assert(reliability(history)<before);
    ageHistory(history,48*3600);
    assert.equal(reliability(history),1);
});

test('diversification is local and preserves a fallback', () => {
    const a = {delegate:1,rank:10};
    const b = {delegate:2,rank:4,creative:{score:4500}};
    const streak = {delegate:1,count:4};
    assert.deepEqual(diversify([a,b],streak),[b,a]);
    assert.deepEqual(diversify([a],streak),[a]);
    assert.equal(diversify([a,{...b,trust:0.6}],streak)[0],a);
    assert.equal(diversify([a,{...b,rank:2}],streak)[0],a);
});

test('work needs ample peers and a substantial deviation', () => {
    assert.equal(difficulty({n:30,c:0},{n:30,c:30,keys:6}),12);
    assert.equal(difficulty({n:30,c:0},{n:30,c:30,keys:4}),0);
    assert.equal(difficulty({n:20,c:0},{n:100,c:1,keys:20}),0);
});

test('campaign samples halve in three hours and client reliability counters in six', () => {
    const row = {age:18, viewer:1, n:2, c:1, paid:1, failed:0};
    assert.equal(summarize([row]).n, 1);
    const history = emptyHistory();
    reservation(history, 'timeout');
    ageHistory(history, 6 * 3600);
    assert.deepEqual(history, {attempts:0.5, misses:0.5, comparisons:0, error:0});
});
