// Wayfarer service for Cloudflare Workers (see README: "Option A"). Free plan, no server to
// look after and no domain needed. One Durable Object holds the single pair, so both phones
// always reach the same state.
import { DurableObject } from 'cloudflare:workers';
import { createCore, parseBody, MAX_BODY } from '../server/core.mjs';

const json = ({ status, body }) => new Response(JSON.stringify(body), {
  status, headers: { 'Content-Type': 'application/json', 'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff' }
});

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
    ctx.blockConcurrencyWhile(async () => {
      const pair = (await ctx.storage.get('pair')) ?? null;
      try {
        // Storage writes are confirmed before the response leaves (Durable Object output gate).
        this.core = createCore({ setupKey: env.SETUP_KEY, pair, save: value => { if (value) ctx.storage.put('pair', value); else ctx.storage.delete('pair'); } });
      } catch (error) { this.problem = error.message; }
    });
  }

  async fetch(request) {
    if (!this.core) return json({ status: 503, body: { error: `Server setup is incomplete: ${this.problem}` } });
    try {
      if (Number(request.headers.get('Content-Length') || 0) > MAX_BODY) return json({ status: 413, body: { error: 'Request too large' } });
      const parsed = parseBody(await request.text());
      if (!parsed.data) return json(parsed);
      return json(this.core.handle({
        method: request.method, path: new URL(request.url).pathname, data: parsed.data,
        auth: (request.headers.get('Authorization') || '').replace(/^Bearer /, ''),
        ip: request.headers.get('CF-Connecting-IP') || ''
      }));
    } catch { return json({ status: 500, body: { error: 'Service unavailable' } }); }
  }
}
