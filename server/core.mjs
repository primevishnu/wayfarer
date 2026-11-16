// Wayfarer service logic, independent of where it runs. Used by the Node server
// (server/index.mjs) and the Cloudflare Worker (worker/index.mjs).
//
// The service holds exactly one pair of two devices. For each device it keeps only the
// latest location, and that location is encrypted on the phone with a key the service never
// receives. Credentials are stored as SHA-256 hashes.
import { randomBytes, createHash, timingSafeEqual } from 'node:crypto';
import { Buffer } from 'node:buffer';

export const INVITE_TTL = 15 * 60_000;        // an invitation must be used within 15 minutes
export const LOCATION_TTL = 24 * 3600_000;    // a last-known location is kept for at most a day
export const PAIR_TTL = 30 * 86400_000;       // a pair nobody has used for 30 days is deleted
export const MAX_BODY = 8192;
const REQUESTS_PER_MINUTE = 180;

const token = () => randomBytes(32).toString('base64url');
const hash = value => createHash('sha256').update(String(value)).digest('hex');
const equal = (a, b) => timingSafeEqual(Buffer.from(hash(a)), Buffer.from(hash(b)));
const reply = (status, body) => ({ status, body });
const GONE = { error: 'This pair no longer exists. Pair again.', gone: true };

/** Parses a request body. Returns { data } or { status, body } describing the failure. */
export function parseBody(text) {
  if (text.length > MAX_BODY) return reply(413, { error: 'Request too large' });
  if (!text) return { data: {} };
  let data;
  try { data = JSON.parse(text); } catch { return reply(400, { error: 'Invalid JSON' }); }
  if (!data || typeof data !== 'object' || Array.isArray(data)) return reply(400, { error: 'Expected a JSON object' });
  return { data };
}

export function createCore({ setupKey, pair = null, save = () => {}, now = Date.now } = {}) {
  if (!setupKey || setupKey.length < 32 || setupKey.startsWith('replace-')) throw new Error('Set a new random SETUP_KEY with at least 32 characters.');
  const limits = new Map();

  /** Drops whatever has expired. Returns true when something was removed. */
  function purge() {
    if (!pair) return false;
    const time = now();
    if (time - pair.touched > PAIR_TTL) { pair = null; save(pair); return true; }
    let changed = false;
    for (const device of pair.devices) {
      if (device.location && time - device.location.receivedAt >= LOCATION_TTL) { device.location = null; changed = true; }
    }
    if (changed) save(pair);
    return changed;
  }

  function limited(ip, time) {
    let bucket = limits.get(ip);
    if (!bucket || time - bucket.at > 60_000) { bucket = { at: time, count: 0 }; limits.set(ip, bucket); }
    if (limits.size > 2048) for (const [key, value] of limits) if (time - value.at > 60_000) limits.delete(key);
    return ++bucket.count > REQUESTS_PER_MINUTE;
  }

  function handle({ method, path, auth = '', data = {}, ip = '' }) {
    const time = now();
    if (limited(ip, time)) return reply(429, { error: 'Too many requests. Try again shortly.' });
    purge();
    if (path === '/pair' && method === 'POST') {
      if (!equal(auth, setupKey)) return reply(401, { error: 'Check the server setup key.' });
      // The setup key belongs to whoever runs the server, so it may also replace a pair whose
      // phones were lost or reset. Without `replace`, an existing pair is never touched.
      if (pair && data.replace !== true) return reply(409, { error: 'This server already has a pair.', exists: true });
      const invite = token(), device = token();
      pair = { id: randomBytes(16).toString('base64url'), invite: hash(invite), inviteUntil: time + INVITE_TTL, touched: time, devices: [{ token: hash(device), seq: 0, location: null }] };
      save(pair);
      return reply(201, { id: pair.id, invite, device, slot: 0 });
    }
    const match = /^\/pair\/([\w-]{22})(?:\/(join|invite|location))?$/.exec(path);
    if (!match) return reply(404, { error: 'Not found' });
    if (!pair || match[1] !== pair.id) return reply(404, GONE);
    const action = match[2];
    if (action === 'join' && method === 'POST') {
      if (pair.devices.length !== 1 || time > pair.inviteUntil || !pair.invite || !equal(hash(auth), pair.invite)) return reply(403, { error: 'This invitation has expired, was already used, or is not valid. Ask for a fresh one.' });
      const device = token();
      pair.devices.push({ token: hash(device), seq: 0, location: null });
      pair.invite = ''; pair.touched = time;
      save(pair);
      return reply(200, { device, slot: 1 });
    }
    const slot = pair.devices.findIndex(device => equal(hash(auth), device.token));
    if (slot < 0) return reply(401, { error: 'These pairing credentials are not valid.' });
    pair.touched = time;
    if (!action && method === 'DELETE') { pair = null; save(pair); return reply(200, { ok: true }); }
    if (action === 'invite' && method === 'POST') {
      if (slot !== 0 || pair.devices.length !== 1) return reply(409, { error: 'Your companion has already joined.' });
      const invite = token();
      pair.invite = hash(invite); pair.inviteUntil = time + INVITE_TTL;
      save(pair);
      return reply(200, { invite });
    }
    if (action === 'location' && (method === 'PUT' || method === 'DELETE')) {
      const device = pair.devices[slot];
      // Sequence numbers only ever grow, so a delayed upload can never undo a later withdrawal.
      if (!Number.isSafeInteger(data.seq) || data.seq <= device.seq) return reply(409, { error: 'Outdated update' });
      if (method === 'PUT' && (typeof data.box !== 'string' || !/^[A-Za-z0-9_-]{40,4096}$/.test(data.box))) return reply(400, { error: 'Invalid encrypted update' });
      device.seq = data.seq;
      device.location = method === 'PUT' ? { box: data.box, receivedAt: time } : null;
      save(pair);
      return reply(200, { ok: true });
    }
    if (!action && method === 'GET') {
      const peer = pair.devices[1 - slot];
      const location = peer?.location && time - peer.location.receivedAt < LOCATION_TTL ? peer.location : null;
      return reply(200, { paired: pair.devices.length === 2, peer: location, serverTime: time });
    }
    return reply(405, { error: 'Unsupported request' });
  }

  return { handle, purge };
}
