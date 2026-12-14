// Wayfarer service for Cloudflare Workers (see README: "Option A"). Free plan, no server to
// look after and no domain needed. One Durable Object holds the single pair, so both phones
// always reach the same state.
import { DurableObject } from 'cloudflare:workers';
import { createCore, parseBody, MAX_BODY } from '../server/core.mjs';

const json = ({ status, body }) => new Response(JSON.stringify(body), {
  status, headers: { 'Content-Type': 'application/json', 'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff' }
});

async function readBody(request) {
  const header = request.headers.get('Content-Length');
  if (header !== null) {
    const len = Number(header);
    if (!Number.isFinite(len) || len < 0) return { error: { status: 400, body: { error: 'Invalid Content-Length' } } };
    if (len > MAX_BODY) return { error: { status: 413, body: { error: 'Request too large' } } };
  }
  if (!request.body) return { text: '' };
  const reader = request.body.getReader();
  const chunks = [];
  let bytes = 0;
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      bytes += value.byteLength;
      if (bytes > MAX_BODY) {
        await reader.cancel().catch(() => {});
        return { error: { status: 413, body: { error: 'Request too large' } } };
      }
      chunks.push(value);
    }
  } finally {
    reader.releaseLock();
  }
  const combined = new Uint8Array(bytes);
  let offset = 0;
  for (const chunk of chunks) { combined.set(chunk, offset); offset += chunk.byteLength; }
  return { text: new TextDecoder().decode(combined) };
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.pathname === '/healthz' && request.method === 'GET') return json({ status: 200, body: { ok: true } });
    return env.PAIR.get(env.PAIR.idFromName('pair')).fetch(request);
  }
};

export class Pair extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.ctx = ctx;
    this.env = env;
    this.queue = Promise.resolve();
    ctx.blockConcurrencyWhile(async () => {
      await this.initFromStorage();
    });
  }

  async initFromStorage() {
    const pair = (await this.ctx.storage.get('pair')) ?? null;
    this.pendingWrite = null;
    try {
      this.core = createCore({
        setupKey: this.env.SETUP_KEY,
        pair,
        save: value => {
          this.pendingWrite = value ? this.ctx.storage.put('pair', value) : this.ctx.storage.delete('pair');
        }
      });
      this.problem = null;
    } catch (error) { this.core = null; this.problem = error.message; }
  }

  enqueue(task) {
    const next = this.queue.then(task, task);
    this.queue = next.catch(() => {});
    return next;
  }

  async syncAlarm() {
    const expiry = this.core?.nextExpiry();
    if (expiry) await this.ctx.storage.setAlarm(expiry);
    else await this.ctx.storage.deleteAlarm();
  }

  async alarm() {
    if (!this.core) return;
    await this.enqueue(async () => {
      this.pendingWrite = null;
      this.core.purge();
      if (this.pendingWrite) await this.pendingWrite;
      await this.syncAlarm();
    });
  }

  async fetch(request) {
    if (!this.core) return json({ status: 503, body: { error: `Server setup is incomplete: ${this.problem}` } });
    try {
      const body = await readBody(request);
      if (body.error) return json(body.error);
      const parsed = parseBody(body.text);
      if (!parsed.data) return json(parsed);
      const header = request.headers.get('Authorization') || '';
      const auth = /^Bearer\s+(.*)$/i.exec(header)?.[1] ?? '';
      const result = await this.enqueue(async () => {
        this.pendingWrite = null;
        const outcome = this.core.handle({
          method: request.method, path: new URL(request.url).pathname, data: parsed.data, auth,
          ip: request.headers.get('CF-Connecting-IP') || ''
        });
        if (this.pendingWrite) {
          try {
            await this.pendingWrite;
            await this.syncAlarm();
          } catch (error) {
            await this.initFromStorage();
            throw error;
          }
        }
        return outcome;
      });
      return json(result);
    } catch { return json({ status: 500, body: { error: 'Service unavailable' } }); }
  }
}
