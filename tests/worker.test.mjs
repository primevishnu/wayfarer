// Unit tests for the Cloudflare Worker Durable Object wrapper (worker/index.mjs).
import test from 'node:test';
import assert from 'node:assert/strict';
import { register } from 'node:module';

const stubUrl = 'data:text/javascript,' + encodeURIComponent(
  'export class DurableObject { constructor(ctx, env) {} }'
);
register('data:text/javascript,' + encodeURIComponent(`
  export async function resolve(specifier, context, nextResolve) {
    if (specifier === 'cloudflare:workers') return { shortCircuit: true, url: ${JSON.stringify(stubUrl)} };
    return nextResolve(specifier, context);
  }
`), import.meta.url);

const { default: worker, Pair } = await import('../worker/index.mjs');

function makeDoEnv(setupKey = 'worker-test-setup-key-with-at-least-32-chars') {
  const store = new Map();
  let ready = Promise.resolve();
  let alarmAt = null;
  let failNextPut = false, failNextAlarm = false;

  const ctx = {
    blockConcurrencyWhile(fn) {
      ready = Promise.resolve().then(fn);
      return ready;
    },
    storage: {
      async transaction(fn) {
        const before = structuredClone(store), previousAlarm = alarmAt;
        try { return await fn(this); }
        catch (error) {
          store.clear();
          for (const [key, value] of before) store.set(key, value);
          alarmAt = previousAlarm;
          throw error;
        }
      },
      async get(key) {
        const value = store.get(key);
        return value === undefined ? undefined : structuredClone(value);
      },
      async put(key, value) {
        if (failNextPut) { failNextPut = false; throw new Error('Simulated storage write failure'); }
        store.set(key, structuredClone(value));
      },
      async delete(key) {
        store.delete(key);
      },
      async setAlarm(ts) {
        if (failNextAlarm) { failNextAlarm = false; throw new Error('Simulated alarm failure'); }
        alarmAt = ts;
      },
      async deleteAlarm() { alarmAt = null; }
    }
  };

  const pairDo = new Pair(ctx, { SETUP_KEY: setupKey });
  const env = {
    SETUP_KEY: setupKey,
    PAIR: {
      idFromName: name => name,
      get: () => ({
        async fetch(req) {
          await ready;
          return pairDo.fetch(req);
        }
      })
    }
  };

  return {
    env,
    pairDo,
    ready: () => ready,
    alarmAt: () => alarmAt,
    store,
    failNextAlarm: () => { failNextAlarm = true; },
    failNextPut: () => { failNextPut = true; }
  };
}

test('worker routes /healthz directly and persists pair + alarm in Durable Object', async () => {
  const setupKey = 'worker-test-setup-key-with-at-least-32-chars';
  const { env, pairDo, alarmAt, store } = makeDoEnv(setupKey);

  const health = await worker.fetch(new Request('https://example.workers.dev/healthz'), env);
  assert.equal(health.status, 200);
  assert.deepEqual(await health.json(), { ok: true });

  const create = await worker.fetch(new Request('https://example.workers.dev/pair', {
    method: 'POST',
    headers: { Authorization: `Bearer ${setupKey}`, 'Content-Type': 'application/json' },
    body: JSON.stringify({})
  }), env);
  assert.equal(create.status, 201);
  const created = await create.json();
  assert.ok(store.has('pair'));
  assert.ok(alarmAt() > Date.now());

  const del = await worker.fetch(new Request(`https://example.workers.dev/pair/${created.id}`, {
    method: 'DELETE',
    headers: { Authorization: `Bearer ${created.device}` }
  }), env);
  assert.equal(del.status, 200);
  assert.equal(store.has('pair'), false);
  assert.equal(alarmAt(), null);

  await pairDo.alarm();
});

test('worker blocks streaming oversized body without Content-Length and rejects bad Content-Length', async () => {
  const setupKey = 'worker-test-setup-key-with-at-least-32-chars';
  const { env } = makeDoEnv(setupKey);

  let pulled = 0;
  const stream = new ReadableStream({
    pull(controller) {
      pulled++;
      controller.enqueue(new Uint8Array(4096).fill(65));
      if (pulled >= 50) controller.close();
    }
  });
  const big = await worker.fetch(new Request('https://example.workers.dev/pair', {
    method: 'POST',
    headers: { Authorization: `Bearer ${setupKey}` },
    body: stream,
    duplex: 'half'
  }), env);
  assert.equal(big.status, 413);
  assert.ok(pulled <= 4, `stopped reading stream early (pulled ${pulled} chunks)`);

  const badLen = await worker.fetch(new Request('https://example.workers.dev/pair', {
    method: 'POST',
    headers: { Authorization: `Bearer ${setupKey}`, 'Content-Length': 'not-a-number' },
    body: '{}'
  }), env);
  assert.equal(badLen.status, 400);
});

test('worker rolls back in-memory state if Durable Object storage write fails', async () => {
  const setupKey = 'worker-test-setup-key-with-at-least-32-chars';
  const { env, failNextPut, store } = makeDoEnv(setupKey);

  failNextPut();
  const failed = await worker.fetch(new Request('https://example.workers.dev/pair', {
    method: 'POST',
    headers: { Authorization: `Bearer ${setupKey}`, 'Content-Type': 'application/json' },
    body: JSON.stringify({})
  }), env);
  assert.equal(failed.status, 500);
  assert.equal(store.has('pair'), false);

  // Subsequent creation succeeds without false 409 conflict from stale memory.
  const retry = await worker.fetch(new Request('https://example.workers.dev/pair', {
    method: 'POST',
    headers: { Authorization: `Bearer ${setupKey}`, 'Content-Type': 'application/json' },
    body: JSON.stringify({})
  }), env);
  assert.equal(retry.status, 201);
});


test('failed expiry write is retried, then location and pair expire without requests', async t => {
  const m = makeDoEnv();
  let time = Date.now();
  t.mock.method(Date, 'now', () => time);
  const send = (path, method, auth, body = {}) => worker.fetch(new Request('https://example.org' + path, {
    method, headers: { Authorization: 'Bearer ' + auth }, body: JSON.stringify(body)
  }), m.env);
  m.failNextAlarm();
  assert.equal((await send('/pair', 'POST', m.env.SETUP_KEY)).status, 500);
  assert.equal(m.store.has('pair'), false);
  assert.equal(m.alarmAt(), null);
  const pair = await (await send('/pair', 'POST', m.env.SETUP_KEY)).json();
  const upload = await send('/pair/' + pair.id + '/location', 'PUT', pair.device, { seq: 1, box: 'a'.repeat(48) });
  assert.equal(upload.status, 200);
  time = m.alarmAt();
  m.failNextPut();
  await assert.rejects(m.pairDo.alarm(), /Simulated/);
  assert.ok(m.store.get('pair').invite);
  await m.pairDo.alarm();
  assert.equal(m.store.get('pair').invite, '');
  assert.ok(m.store.get('pair').devices[0].location);
  assert.ok(m.alarmAt() > time);
  time = m.alarmAt();
  await m.pairDo.alarm();
  assert.equal(m.store.get('pair').devices[0].location, null);
  assert.ok(m.alarmAt() > time);
  time = m.alarmAt();
  await m.pairDo.alarm();
  assert.equal(m.store.has('pair'), false);
  assert.equal(m.alarmAt(), null);
});
