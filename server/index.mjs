// Wayfarer service for Node.js (see README: "Option B"). State is one small JSON file.
import http from 'node:http';
import { Buffer } from 'node:buffer';
import { readFileSync, mkdirSync, writeFileSync, renameSync, rmSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { createCore, parseBody, MAX_BODY } from './core.mjs';

export function createService({ setupKey, file, now = Date.now, trustProxy = false } = {}) {
  let stored = null;
  if (file) {
    mkdirSync(path.dirname(file), { recursive: true, mode: 0o700 });
    try { stored = JSON.parse(readFileSync(file, 'utf8')); } catch (error) { if (error.code !== 'ENOENT') throw error; }
  }
  const save = pair => {
    if (!file) return;
    if (!pair) { rmSync(file, { force: true }); return; }
    try { writeFileSync(file + '.tmp', JSON.stringify(pair), { mode: 0o600 }); }
    catch (error) {
      if (error.code !== 'ENOENT') throw error;
      mkdirSync(path.dirname(file), { recursive: true, mode: 0o700 });
      writeFileSync(file + '.tmp', JSON.stringify(pair), { mode: 0o600 });
    }
    renameSync(file + '.tmp', file); // atomic: a crash never leaves a half-written file
  };
  const core = createCore({ setupKey, pair: stored, save, now });
  const server = http.createServer(async (req, res) => {
    res.setHeader('Cache-Control', 'no-store');
    res.setHeader('X-Content-Type-Options', 'nosniff');
    const send = ({ status, body }) => { res.writeHead(status, { 'Content-Type': 'application/json' }); res.end(JSON.stringify(body)); };
    try {
      let url;
      try { url = new URL(req.url, 'http://local'); }
      catch { return send({ status: 400, body: { error: 'Invalid request URL' } }); }
      if (url.pathname === '/healthz' && req.method === 'GET') return send({ status: 200, body: { ok: true } });
      const chunks = [];
      let bytes = 0;
      for await (const part of req) {
        bytes += part.length;
        if (bytes > MAX_BODY) {
          res.setHeader('Connection', 'close');
          return send({ status: 413, body: { error: 'Request too large' } });
        }
        chunks.push(part);
      }
      const parsed = parseBody(Buffer.concat(chunks, bytes).toString('utf8'));
      if (!parsed.data) return send(parsed);
      // Behind the bundled Caddy proxy every request arrives from Caddy's address, so the real
      // client is the last entry Caddy appended to X-Forwarded-For.
      const forwarded = trustProxy ? String(req.headers['x-forwarded-for'] || '').split(',').pop().trim() : '';
      const header = req.headers.authorization || '';
      const auth = /^Bearer\s+(.*)$/i.exec(header)?.[1] ?? '';
      send(core.handle({
        method: req.method, path: url.pathname, data: parsed.data, auth,
        ip: forwarded || req.socket.remoteAddress || ''
      }));
    } catch { if (!res.headersSent) send({ status: 500, body: { error: 'Service unavailable' } }); else res.end(); }
  });
  server.requestTimeout = 15000; server.headersTimeout = 10000;
  server.keepAliveTimeout = 75000;   // longer than the phones' one-minute rhythm, so their connection is reused
  const cleanup = setInterval(() => core.purge(), 60000);
  cleanup.unref();
  server.on('close', () => clearInterval(cleanup));
  return server;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    createService({ setupKey: process.env.SETUP_KEY, file: process.env.STATE_FILE || './data/pair.json', trustProxy: process.env.TRUST_PROXY === 'true' })
      .listen(Number(process.env.PORT || 3000), '0.0.0.0', () => console.log('Wayfarer service is running.'));
  } catch (error) { console.error(error.message); process.exitCode = 1; }
}
