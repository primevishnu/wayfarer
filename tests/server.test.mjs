// Service tests. By default they run against the Node server in-process, with a controllable
// clock. Set WAYFARER_URL and WAYFARER_SETUP_KEY to run the clock-independent tests against a
// deployed service instead (for example the Cloudflare Worker under `wrangler dev`).
import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import net from 'node:net';
import { mkdtempSync, readFileSync, existsSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { createService } from '../server/index.mjs';
import { LOCATION_TTL, INVITE_TTL, PAIR_TTL } from '../server/core.mjs';

const external = process.env.WAYFARER_URL;
const key = process.env.WAYFARER_SETUP_KEY || 'test-only-setup-key-with-at-least-32-characters';
const box = 'A'.repeat(100);

async function start(t, options = {}) {
  let time = 1_000_000;
  const clock = { advance: ms => { time += ms; } };
  if (external) return { url: external.replace(/\/$/, ''), clock: null };
  const server = createService({ setupKey: key, now: () => time, ...options });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  t.after(() => { server.closeAllConnections(); return new Promise(resolve => server.close(resolve)); });
  return { url: `http://127.0.0.1:${server.address().port}`, clock };
}
const client = url => async (route, method = 'GET', auth = '', data) => {
  const response = await fetch(url + route, { method, headers: { Authorization: `Bearer ${auth}`, 'Content-Type': 'application/json' }, body: data ? JSON.stringify(data) : undefined });
  return { status: response.status, ...await response.json() };
};
/** Creates a pair, replacing any earlier one so tests can share an external service. */
async function pairUp(call) {
  const a = await call('/pair', 'POST', key, { replace: true });
  assert.equal(a.status, 201);
  const base = '/pair/' + a.id;
  const b = await call(base + '/join', 'POST', a.invite, {});
  assert.equal(b.status, 200);
  return { a, b, base };
}

test('only the setup key creates a pair, and an existing pair is never replaced by accident', async t => {
  const { url } = await start(t), call = client(url);
  assert.equal((await call('/healthz')).ok, true);
  assert.equal((await call('/pair', 'POST', 'wrong', {})).status, 401);
  const first = await call('/pair', 'POST', key, { replace: true });
  assert.equal(first.status, 201);
  const refused = await call('/pair', 'POST', key, {});
  assert.equal(refused.status, 409);
  assert.equal(refused.exists, true);
  assert.equal((await call('/pair/' + first.id, 'GET', first.device)).status, 200, 'the refused request left the pair alone');
  const replaced = await call('/pair', 'POST', key, { replace: true });
  assert.equal(replaced.status, 201);
  const old = await call('/pair/' + first.id, 'GET', first.device);
  assert.equal(old.status, 404);
  assert.equal(old.gone, true, 'the old phones are told their pair is gone');
});

test('a pair holds exactly two devices and an invitation works once', async t => {
  const { url } = await start(t), call = client(url);
  const a = await call('/pair', 'POST', key, { replace: true });
  const base = '/pair/' + a.id;
  assert.equal((await call(base, 'GET', a.device)).paired, false);
  assert.equal((await call(base + '/join', 'POST', 'not-the-invitation', {})).status, 403);
  const b = await call(base + '/join', 'POST', a.invite, {});
  assert.equal(b.status, 200);
  assert.equal((await call(base + '/join', 'POST', a.invite, {})).status, 403, 'a third device cannot reuse the invitation');
  assert.equal((await call(base + '/invite', 'POST', a.device, {})).status, 409, 'no new invitation once the pair is full');
  assert.equal((await call(base, 'GET', a.invite)).status, 401, 'an invitation is not a device credential');
  assert.equal((await call(base, 'GET', a.device)).paired, true);
});

test('each device sees only the other one, and withdrawals cannot be undone by late uploads', async t => {
  const { url } = await start(t), call = client(url);
  const { a, b, base } = await pairUp(call);
  assert.equal((await call(base + '/location', 'PUT', a.device, { seq: 1, box })).status, 200);
  assert.equal((await call(base, 'GET', b.device)).peer.box, box);
  assert.equal((await call(base, 'GET', a.device)).peer, null, 'your own location is not echoed back');
  assert.equal((await call(base + '/location', 'PUT', b.device, { seq: 1, box: 'invalid!' })).status, 400);
  assert.equal((await call(base + '/location', 'PUT', b.device, { seq: 1 })).status, 400);
  assert.equal((await call(base + '/location', 'DELETE', a.device, { seq: 3 })).status, 200);
  assert.equal((await call(base + '/location', 'PUT', a.device, { seq: 2, box })).status, 409, 'an upload from before the withdrawal is refused');
  assert.equal((await call(base, 'GET', b.device)).peer, null);
  assert.equal((await call(base + '/location', 'PUT', a.device, { seq: 4, box })).status, 200);
  assert.equal((await call(base, 'GET', b.device)).peer.box, box);
});

test('either person can disconnect, which revokes both phones', async t => {
  const { url } = await start(t), call = client(url);
  const { a, b, base } = await pairUp(call);
  assert.equal((await call(base, 'DELETE', 'wrong')).status, 401);
  assert.equal((await call(base, 'DELETE', b.device)).status, 200);
  const after = await call(base, 'GET', a.device);
  assert.equal(after.status, 404);
  assert.equal(after.gone, true);
  assert.equal((await call('/pair', 'POST', key, {})).status, 201, 'the server is free for a new pair');
});

test('malformed and oversized requests are refused', async t => {
  const { url } = await start(t), call = client(url);
  const { a, base } = await pairUp(call);
  const raw = body => fetch(url + base + '/location', { method: 'PUT', headers: { Authorization: `Bearer ${a.device}` }, body });
  assert.equal((await raw('{')).status, 400);
  assert.equal((await raw('[1]')).status, 400);
  assert.equal((await raw(JSON.stringify({ seq: 9, box: 'A'.repeat(9000) }))).status, 413);
  assert.equal((await call('/pair/not-a-real-id', 'GET', a.device)).status, 404);
  assert.equal((await call(base + '/unknown', 'GET', a.device)).status, 404);
});

test('invitations expire, and a fresh one replaces the old one', { skip: !!external }, async t => {
  const { url, clock } = await start(t), call = client(url);
  const a = await call('/pair', 'POST', key, {});
  const base = '/pair/' + a.id;
  clock.advance(INVITE_TTL + 1000);
  assert.equal((await call(base + '/join', 'POST', a.invite, {})).status, 403);
  const fresh = await call(base + '/invite', 'POST', a.device, {});
  assert.equal((await call(base + '/join', 'POST', a.invite, {})).status, 403, 'the old invitation stays dead');
  assert.equal((await call(base + '/join', 'POST', fresh.invite, {})).status, 200);
});

test('a last-known location is kept for a day, then removed from the server and its file', { skip: !!external }, async t => {
  const file = path.join(mkdtempSync(path.join(tmpdir(), 'wayfarer-')), 'state.json');
  const { url, clock } = await start(t, { file }), call = client(url);
  const { a, b, base } = await pairUp(call);
  await call(base + '/location', 'PUT', a.device, { seq: 1, box });
  clock.advance(LOCATION_TTL - 60_000);
  const late = await call(base, 'GET', b.device);
  assert.equal(late.peer.box, box, 'still available just before the limit');
  assert.equal(late.serverTime - late.peer.receivedAt, LOCATION_TTL - 60_000, 'its age is reported honestly');
  clock.advance(60_000);
  assert.equal((await call(base, 'GET', b.device)).peer, null);
  const stored = readFileSync(file, 'utf8');
  assert.ok(!stored.includes(box), 'the expired location is gone from disk');
  assert.ok(!stored.includes(a.device) && !stored.includes(b.device) && !stored.includes(a.invite), 'credentials are stored only as hashes');
  assert.equal((await call(base, 'DELETE', a.device)).status, 200);
  assert.equal(existsSync(file), false, 'disconnecting deletes the state file');
});

test('state survives a restart, and an unused pair is deleted after 30 days', { skip: !!external }, async t => {
  const file = path.join(mkdtempSync(path.join(tmpdir(), 'wayfarer-')), 'state.json');
  const first = await start(t, { file }), call = client(first.url);
  const { a, b, base } = await pairUp(call);
  await call(base + '/location', 'PUT', a.device, { seq: 5, box });
  const second = await start(t, { file }), again = client(second.url);
  assert.equal((await again(base, 'GET', b.device)).peer.box, box, 'a restarted server still knows the pair');
  assert.equal((await again(base + '/location', 'PUT', a.device, { seq: 5, box })).status, 409, 'and its sequence numbers');
  second.clock.advance(PAIR_TTL + 1000);
  assert.equal((await again(base, 'GET', b.device)).status, 404);
});

test('one address cannot flood the service', { skip: !!external }, async t => {
  const { url } = await start(t), call = client(url);
  let limited = 0;
  for (let i = 0; i < 200; i++) if ((await call('/pair', 'POST', 'wrong', {})).status === 429) limited++;
  assert.equal(limited, 20);
});

test('GET-only activity keeps a pair alive across server restarts', { skip: !!external }, async t => {
  const file = path.join(mkdtempSync(path.join(tmpdir(), 'wayfarer-')), 'state.json');
  const first = await start(t, { file }), call = client(first.url);
  const { a, b, base } = await pairUp(call);
  first.clock.advance(PAIR_TTL - 2 * 3600_000);
  assert.equal((await call(base, 'GET', b.device)).status, 200);
  const second = await start(t, { file }), again = client(second.url);
  second.clock.advance(PAIR_TTL - 2 * 3600_000 + 3 * 3600_000);
  assert.equal((await again(base, 'GET', a.device)).status, 200, 'touched persisted across restart');
});

test('multi-byte UTF-8 JSON split across TCP chunks is decoded without corruption', { skip: !!external }, async t => {
  const { url } = await start(t);
  const { port } = new URL(url);
  const raw = await new Promise((resolve, reject) => {
    const socket = net.connect(Number(port), '127.0.0.1', () => {
      const body = Buffer.from(JSON.stringify({ replace: false, note: '🧭' }), 'utf8');
      const header = Buffer.from(
        `POST /pair HTTP/1.1\r\nHost: 127.0.0.1:${port}\r\nAuthorization: Bearer ${key}\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n`
      );
      const split = body.length - 3; // split inside the 4-byte emoji UTF-8 sequence
      socket.write(Buffer.concat([header, body.subarray(0, split)]));
      setTimeout(() => socket.end(body.subarray(split)), 20);
    });
    let data = '';
    socket.on('data', chunk => { data += chunk.toString('utf8'); });
    socket.on('end', () => resolve(data));
    socket.on('error', reject);
  });
  assert.ok(raw.startsWith('HTTP/1.1 201 '), raw);
});

test('oversized body closes keep-alive cleanly with 413 and rate-limiter caps memory', { skip: !!external }, async t => {
  const { url } = await start(t, { trustProxy: true });
  const call = client(url);
  const { a, base } = await pairUp(call);
  const big = await new Promise((resolve, reject) => {
    const req = http.request(url + base + '/location', {
      method: 'PUT',
      headers: { Authorization: `Bearer ${a.device}`, 'Content-Type': 'application/json', Connection: 'keep-alive' }
    }, res => {
      let body = '';
      res.on('data', d => { body += d; });
      res.on('end', () => resolve({ status: res.statusCode, connection: res.headers.connection, body }));
    });
    req.on('error', reject);
    req.end(JSON.stringify({ seq: 1, box: 'A'.repeat(9000) }));
  });
  assert.equal(big.status, 413);
  assert.equal(big.connection, 'close');

  for (let i = 0; i < 4500; i += 25) {
    const batch = [];
    for (let j = i; j < i + 25; j++) {
      batch.push(fetch(url + '/pair', {
        method: 'POST',
        headers: { Authorization: 'Bearer wrong', 'X-Forwarded-For': `10.0.${Math.floor(j / 256)}.${j % 256}` },
        body: '{}'
      }).then(res => assert.equal(res.status, 401)));
    }
    await Promise.all(batch);
  }
});
