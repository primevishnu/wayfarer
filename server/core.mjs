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
const TOUCH_PERSIST_INTERVAL = 60 * 60_000;
const MAX_LIMIT_BUCKETS = 4096;

const token = () => randomBytes(32).toString('base64url');
const digest = value => createHash('sha256').update(String(value)).digest();
const hash = value => digest(value).toString('hex');
const equalDigest = (raw, expected) => timingSafeEqual(digest(raw), expected);
const equalHash = (raw, hex) => typeof hex === 'string' && /^[0-9a-f]{64}$/i.test(hex)
  ? timingSafeEqual(digest(raw), Buffer.from(hex, 'hex'))
  : false;
const reply = (status, body) => ({ status, body });
const GONE = { error: 'This pair no longer exists. Pair again.', gone: true };

/** Parses a request body. Returns { data } or { status, body } describing the failure. */
export function parseBody(text) {
  if (Buffer.byteLength(text, 'utf8') > MAX_BODY) return reply(413, { error: 'Request too large' });
  if (!text) return { data: {} };
  let data;
  try { data = JSON.parse(text); } catch { return reply(400, { error: 'Invalid JSON' }); }
  if (!data || typeof data !== 'object' || Array.isArray(data)) return reply(400, { error: 'Expected a JSON object' });
  return { data };
}

export function createCore({ setupKey, pair = null, save = () => {}, now = Date.now } = {}) {
  if (typeof setupKey !== 'string' || setupKey.trim().length < 32 || setupKey.startsWith('replace-')) {
    throw new Error('Set a new random SETUP_KEY with at least 32 characters.');
  }
  const setupKeyDigest = digest(setupKey);
  const limits = new Map();
  let lastPrune = 0;
  let lastSavedTouch = pair ? pair.touched : 0;

  function persist() {
    lastSavedTouch = pair ? pair.touched : 0;
    save(pair);
  }

  /** Drops whatever has expired. Returns true when something was removed. */
  function purge() {
    if (!pair) return false;
    const time = now();
    if (time - pair.touched > PAIR_TTL) { pair = null; persist(); return true; }
    let changed = false;
    if (pair.invite && time > pair.inviteUntil) { pair.invite = ''; pair.inviteUntil = 0; changed = true; }
    for (const device of pair.devices) {
      if (device.location && time - device.location.receivedAt >= LOCATION_TTL) { device.location = null; changed = true; }
    }
    if (changed) persist();
    return changed;
  }

  /** Earliest timestamp at which the pair, an invite, or a stored location expires. */
  function nextExpiry() {
    if (!pair) return null;
    let soonest = pair.touched + PAIR_TTL + 1;
    if (pair.invite && pair.inviteUntil > 0) soonest = Math.min(soonest, pair.inviteUntil + 1);
    for (const device of pair.devices) {
      if (device.location) soonest = Math.min(soonest, device.location.receivedAt + LOCATION_TTL);
    }
    return soonest;
  }

  function limited(ip, time) {
    const key = ip || 'unknown';
    let bucket = limits.get(key);
    if (!bucket || time - bucket.at > 60_000) {
      if (bucket) limits.delete(key);
      bucket = { at: time, count: 0 };
      limits.set(key, bucket);
    }
    if (limits.size > 2048 && (time - lastPrune > 5000 || limits.size >= MAX_LIMIT_BUCKETS)) {
      lastPrune = time;
      for (const [entryKey, entryValue] of limits) if (time - entryValue.at > 60_000) limits.delete(entryKey);
      while (limits.size > MAX_LIMIT_BUCKETS) limits.delete(limits.keys().next().value);
    }
    return ++bucket.count > REQUESTS_PER_MINUTE;
  }

  function handle({ method, path, auth = '', data = {}, ip = '' }) {
    const time = now();
    if (limited(ip, time)) return reply(429, { error: 'Too many requests. Try again shortly.' });
    purge();
    if (path === '/pair' && method === 'POST') {
      if (!equalDigest(auth, setupKeyDigest)) return reply(401, { error: 'Check the server setup key.' });
      // The setup key belongs to whoever runs the server, so it may also replace a pair whose
      // phones were lost or reset. Without `replace`, an existing pair is never touched.
      if (pair && data.replace !== true) return reply(409, { error: 'This server already has a pair.', exists: true });
      const invite = token(), device = token();
      pair = { id: randomBytes(16).toString('base64url'), invite: hash(invite), inviteUntil: time + INVITE_TTL, touched: time, devices: [{ token: hash(device), seq: 0, location: null }] };
      persist();
      return reply(201, { id: pair.id, invite, device, slot: 0 });
    }
    const match = /^\/pair\/([\w-]{22})(?:\/(join|invite|location))?$/.exec(path);
    if (!match) return reply(404, { error: 'Not found' });
    if (!pair || match[1] !== pair.id) return reply(404, GONE);
    const action = match[2];
    if (action === 'join' && method === 'POST') {
      if (pair.devices.length !== 1 || time > pair.inviteUntil || !pair.invite || !equalHash(auth, pair.invite)) return reply(403, { error: 'This invitation has expired, was already used, or is not valid. Ask for a fresh one.' });
      const device = token();
      pair.devices.push({ token: hash(device), seq: 0, location: null });
      pair.invite = ''; pair.inviteUntil = 0; pair.touched = time;
      persist();
      return reply(200, { device, slot: 1 });
    }
    const slot = pair.devices.findIndex(device => equalHash(auth, device.token));
    if (slot < 0) return reply(401, { error: 'These pairing credentials are not valid.' });
    pair.touched = time;
    if (!action && method === 'DELETE') { pair = null; persist(); return reply(200, { ok: true }); }
    if (action === 'invite' && method === 'POST') {
      if (slot !== 0 || pair.devices.length !== 1) return reply(409, { error: 'Your companion has already joined.' });
      const invite = token();
      pair.invite = hash(invite); pair.inviteUntil = time + INVITE_TTL;
      persist();
      return reply(200, { invite });
    }
    if (action === 'location' && (method === 'PUT' || method === 'DELETE')) {
      const device = pair.devices[slot];
      // Sequence numbers only ever grow, so a delayed upload can never undo a later withdrawal.
      if (!Number.isSafeInteger(data.seq) || data.seq <= device.seq) return reply(409, { error: 'Outdated update' });
      if (method === 'PUT' && (typeof data.box !== 'string' || !/^[A-Za-z0-9_-]{40,4096}$/.test(data.box))) return reply(400, { error: 'Invalid encrypted update' });
      device.seq = data.seq;
      device.location = method === 'PUT' ? { box: data.box, receivedAt: time } : null;
      persist();
      return reply(200, { ok: true });
    }
    if (!action && method === 'GET') {
      if (time - lastSavedTouch >= TOUCH_PERSIST_INTERVAL) persist();
      const peer = pair.devices[1 - slot];
      const location = peer?.location && time - peer.location.receivedAt < LOCATION_TTL ? peer.location : null;
      return reply(200, { paired: pair.devices.length === 2, peer: location, serverTime: time });
    }
    return reply(405, { error: 'Unsupported request' });
  }

  return { handle, purge, nextExpiry };
}
