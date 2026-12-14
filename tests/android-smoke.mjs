// End-to-end check on an Android emulator that is already running, with synthetic GPS only.
// This script plays the companion: it creates the pair over HTTP, the app joins it, and both
// directions are verified by actually decrypting what the other side sent.
//   python scripts/build-apk.py --test && node tests/android-smoke.mjs        (add --reboot for the restart check)
// It clears only the test app's own data on the emulator. Never run it against a personal phone.
import { execFileSync, spawn } from 'node:child_process';
import { randomBytes, createCipheriv, createDecipheriv } from 'node:crypto';
import { rmSync, writeFileSync, mkdirSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const adbPath = process.env.ADB || 'C:/Android/Sdk/platform-tools/adb.exe';
const adb = (...args) => execFileSync(adbPath, args, { encoding: 'utf8', maxBuffer: 64 << 20, stdio: ['ignore', 'pipe', 'pipe'] });
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
const pkg = 'app.wayfarer.two', port = 3140, setupKey = 'test-local-setup-key-never-used-in-production';
const serverUrl = `http://127.0.0.1:${port}`, fromEmulator = `http://10.0.2.2:${port}`;
const pass = text => console.log('PASS: ' + text);

async function until(check, what, seconds = 60) {
  const end = Date.now() + seconds * 1000;
  let last;
  for (;;) {
    try { const value = await check(); if (value) return value; } catch (error) { last = error; }
    if (Date.now() > end) throw new Error(`Timed out: ${what}${last ? ' (' + last.message.split('\n')[0] + ')' : ''}`);
    await sleep(1000);
  }
}
const unescape = text => text.replace(/&#(\d+);/g, (_, n) => String.fromCodePoint(+n)).replace(/&quot;/g, '"').replace(/&apos;/g, "'").replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&amp;/g, '&');
function screen() {
  adb('shell', 'uiautomator', 'dump', '/data/local/tmp/wayfarer-ui.xml');
  const xml = adb('shell', 'cat', '/data/local/tmp/wayfarer-ui.xml');
  return [...xml.matchAll(/<node [^>]*>/g)].map(([node]) => {
    const get = name => unescape((new RegExp(` ${name}="([^"]*)"`).exec(node) || [, ''])[1]);
    const b = get('bounds').match(/\d+/g)?.map(Number) || [0, 0, 0, 0];
    return { text: get('text'), label: get('content-desc'), id: get('resource-id'), x: (b[0] + b[2]) / 2, y: (b[1] + b[3]) / 2, visible: b[2] > b[0] && b[3] > b[1] };
  });
}
const texts = () => screen().map(n => n.text).filter(Boolean).join('\n');
const shows = text => texts().includes(text);
// Waits until the page shows something, scrolling through it while waiting.
let scrolls = 0;
const look = (check, what, seconds = 60) => until(() => {
  if (check(texts())) return true;
  if (++scrolls % 3 === 0) { adb('shell', 'input', 'swipe', '540', '700', '540', '2100', '150'); adb('shell', 'input', 'swipe', '540', '700', '540', '2100', '150'); }
  else adb('shell', 'input', 'swipe', '540', '1700', '540', '1000', '250');
  return false;
}, what, seconds);
async function tap(label, seconds = 40) {
  let attempt = 0;
  await until(() => {
    const nodes = screen();
    const anr = nodes.find(n => n.id === 'android:id/aerr_wait');   // a slow emulator's "not responding" dialog
    if (anr) { adb('shell', 'input', 'tap', String(anr.x), String(anr.y)); return false; }
    const wanted = label.toLowerCase();   // an input field (matched by its description) wins over its caption
    const hit = nodes.find(n => n.visible && n.label.toLowerCase() === wanted) || nodes.find(n => n.visible && n.text.toLowerCase() === wanted);
    if (hit) { adb('shell', 'input', 'tap', String(Math.round(hit.x)), String(Math.round(hit.y))); return true; }
    // Not on screen: scroll down the page, and back to the top every few tries.
    if (++attempt % 5 === 0) adb('shell', 'input', 'swipe', '540', '700', '540', '2100', '200');
    else adb('shell', 'input', 'swipe', '540', '1700', '540', '900', '250');
    return false;
  }, `tap "${label}"`, seconds);
  await sleep(700);
}
// With the on-screen keyboard open, a slow emulator drops keys from long input, so text is
// typed in short pieces and then read back from the field.
async function type(label, value) {
  await tap(label);
  for (let at = 0; at < value.length; at += 24) { adb('shell', 'input', 'text', value.slice(at, at + 24)); await sleep(250); }
  await until(() => screen().some(n => n.label.toLowerCase() === label.toLowerCase() && (n.text === value || /^[•*]+$/.test(n.text) && n.text.length === value.length)), `"${label}" holds the typed text`, 15);
}
const shot = name => { mkdirSync(path.join(root, 'build'), { recursive: true }); writeFileSync(path.join(root, 'build', name), execFileSync(adbPath, ['exec-out', 'screencap', '-p'], { maxBuffer: 64 << 20 })); };

// ---- The companion's side: plain HTTP plus the same encryption the app uses ----
async function call(route, method = 'GET', auth = '', data) {
  for (let attempt = 0; ; attempt++) {
    try {
      // A fresh connection each time: an idle kept-alive one can be closed under us mid-request.
      const response = await fetch(serverUrl + route, { method, headers: { Authorization: `Bearer ${auth}`, 'Content-Type': 'application/json', Connection: 'close' }, body: data ? JSON.stringify(data) : undefined });
      return { status: response.status, ...await response.json() };
    } catch (error) { if (attempt >= 2) throw error; await sleep(300); }
  }
}
function seal(key, context, value) {
  const iv = randomBytes(12), cipher = createCipheriv('aes-256-gcm', key, iv);
  cipher.setAAD(Buffer.from(context));
  return Buffer.concat([iv, cipher.update(JSON.stringify(value)), cipher.final(), cipher.getAuthTag()]).toString('base64url');
}
function open(key, context, box) {
  const all = Buffer.from(box, 'base64url'), decipher = createDecipheriv('aes-256-gcm', key, all.subarray(0, 12));
  decipher.setAAD(Buffer.from(context));
  decipher.setAuthTag(all.subarray(all.length - 16));
  return JSON.parse(Buffer.concat([decipher.update(all.subarray(12, all.length - 16)), decipher.final()]).toString());
}

await until(() => adb('shell', 'getprop', 'sys.boot_completed').trim() === '1', 'emulator booted', 180);
console.log(adb('install', '-r', path.join(root, 'build/apk/Wayfarer-test.apk')).trim());
adb('shell', 'pm', 'clear', pkg);
for (const permission of ['ACCESS_FINE_LOCATION', 'ACCESS_COARSE_LOCATION', 'POST_NOTIFICATIONS']) adb('shell', 'pm', 'grant', pkg, 'android.permission.' + permission);
const stateFile = path.join(root, 'build/test-state.json');
rmSync(stateFile, { force: true });
const server = spawn(process.execPath, ['server/index.mjs'], { cwd: root, env: { ...process.env, SETUP_KEY: setupKey, PORT: String(port), STATE_FILE: stateFile }, stdio: 'ignore' });
try {
  await until(async () => (await call('/healthz')).ok, 'test server ready', 15);
  const key = randomBytes(32);
  const mine = await call('/pair', 'POST', setupKey, { replace: true });
  const base = '/pair/' + mine.id;
  const invitation = 'WAY1.' + Buffer.from(JSON.stringify({ s: fromEmulator, r: mine.id, i: mine.invite, k: key.toString('base64url') })).toString('base64url');
  let seq = Date.now();
  const share = (lat, lon) => call(base + '/location', 'PUT', mine.device, { seq: ++seq, box: seal(key, `${mine.id}:0`, { lat, lon, accuracy: 12, ageMs: 0, seq }) });
  const appPosition = async () => { const answer = await call(base, 'GET', mine.device); return answer.peer ? open(key, `${mine.id}:1`, answer.peer.box) : null; };

  adb('shell', 'am', 'start', '-W', '-n', `${pkg}/.MainActivity`);
  await until(() => shows('Wayfarer') && shows('Create our pair'), 'home screen');
  shot('01-unpaired.png');
  if (shows('Begin sharing')) throw new Error('Sharing must not be offered before pairing');
  pass('starts unpaired, with nothing shared');

  await tap('Join with an invitation');
  await type('INVITATION', invitation);
  await tap('Review');
  await until(() => shows('10.0.2.2') || texts().includes('10.0.2.2'), 'server shown for review');
  await tap('Join');
  await until(async () => (await call(base, 'GET', mine.device)).paired, 'app joined the pair');
  if (await appPosition()) throw new Error('Joining must not share a location');
  pass('joins by invitation after showing the server; joining shares nothing');

  await share(12.9816, 77.6046);
  await look(t => t.includes('12.98160° N, 77.60460° E'), 'companion position decrypted and shown');
  shot('02-companion-seen.png');
  pass('shows the companion\'s decrypted position while not sharing itself');

  // Seed GPS before enabling sharing so the first upload can't race the emulator's default fix.
  const fix = () => adb('emu', 'geo', 'fix', '77.5946', '12.9716');
  fix();
  await tap('Begin sharing');
  await tap('I agree, begin');
  await look(t => t.includes('Stop sharing'), 'sharing started');
  const uploaded = await until(async () => {
    fix();
    const point = await appPosition();
    return point && Math.abs(point.lat - 12.9716) <= 1e-4 && Math.abs(point.lon - 77.5946) <= 1e-4 ? point : null;
  }, 'app uploaded the injected GPS fix', 120);
  if (JSON.stringify(await call(base, 'GET', mine.device)).includes('12.97')) throw new Error('The server could read the position');
  pass(`uploads its GPS fix encrypted; the companion decrypts ${uploaded.lat}, ${uploaded.lon} (accuracy ${uploaded.accuracy} m)`);
  await look(t => /1\.[4-6] km to the north-east/.test(t), 'distance and direction shown');
  shot('03-sharing.png');
  pass('shows distance and direction between the two');

  await share(12.9716, 77.5946);
  await look(t => t.includes('Right beside you'), 'together state');
  // The server must not be able to roll the companion back to an earlier position.
  const replay = seal(key, `${mine.id}:0`, { lat: 1, lon: 1, accuracy: 5, ageMs: 0, seq: 5 });
  await call(base + '/location', 'PUT', mine.device, { seq: ++seq, box: replay });
  await look(t => t.includes('could not be read'), 'outdated position refused');
  if (texts().includes('1.00000° N')) throw new Error('A replayed position was shown');
  await share(12.9816, 77.6046);
  await look(t => /km to the north-east/.test(t), 'recovers after a valid update');
  pass('refuses a replayed older position, then recovers');

  await tap('Stop sharing');
  await until(async () => (await appPosition()) === null, 'position withdrawn from the server', 30);
  await look(t => t.includes('Begin sharing'), 'stopped state');
  await look(t => t.includes('Not sharing'), 'own position no longer collected');
  await look(t => t.includes('12.98160° N, 77.60460° E'), 'companion position stays visible after stopping', 30);
  pass('Stop withdraws the position from the server at once');

  if (process.argv.includes('--reboot')) {
    adb('shell', 'pm', 'grant', pkg, 'android.permission.ACCESS_BACKGROUND_LOCATION');
    adb('shell', 'dumpsys', 'deviceidle', 'whitelist', '+' + pkg);
    await tap('Resume after restart: off');
    await tap('Continue');
    await look(t => t.includes('Resume after restart: on'), 'always-on enabled');
    await tap('Begin sharing');
    await tap('I agree, begin');
    await until(async () => { fix(); return appPosition(); }, 'sharing again before restart', 120);
    console.log('Restarting the emulator…');
    adb('reboot');
    await sleep(15000);
    await until(() => adb('shell', 'getprop', 'sys.boot_completed').trim() === '1', 'emulator restarted', 420);
    // The app is not opened: sharing has to come back by itself.
    await until(() => /isForeground=true/.test(adb('shell', 'dumpsys', 'activity', 'services', pkg)), 'sharing service running after restart', 180);
    const after = await until(async () => { adb('emu', 'geo', 'fix', '77.5900', '12.9700'); const p = await appPosition(); return p && Math.abs(p.lat - 12.97) < 1e-4 ? p : null; }, 'fresh position uploaded after restart', 180);
    pass(`resumes by itself after a restart and uploads ${after.lat}, ${after.lon}`);
    adb('shell', 'am', 'start', '-W', '-n', `${pkg}/.MainActivity`);
    await look(t => t.includes('Stop sharing'), 'app shows sharing after restart');
  } else {
    await tap('Begin sharing');
    await tap('I agree, begin');
    await look(t => t.includes('Stop sharing'), 'sharing again');
  }

  await call(base, 'DELETE', mine.device);   // the companion disconnects
  await look(t => t.includes('Forget this pair'), 'app notices the pair is gone', 90);
  if (shows('Stop sharing')) throw new Error('Sharing should end when the pair is gone');
  shot('04-pair-gone.png');
  await tap('Forget this pair');
  await until(() => shows('Create our pair') && !shows('YOUR COMPANION'), 'back to unpaired');
  pass('notices a disconnect by the companion, stops sharing and can start over');

  await tap('Create our pair');
  await type('SERVER ADDRESS', fromEmulator);
  await type('SERVER SETUP KEY', setupKey);
  await tap('Create');
  await until(() => texts().includes('Send this to your companion'), 'invitation offered');
  shot('05-invitation.png');
  await tap('Close');
  await look(t => t.includes('Send a fresh invitation'), 'fresh invitation offered');
  await look(t => t.includes('Awaiting your companion'), 'waiting for companion');
  const created = await call('/pair', 'POST', setupKey, {});
  if (created.status !== 409) throw new Error('The app did not create a pair on the server');
  pass('creates a pair and offers a one-use invitation');
  console.log('ALL ANDROID CHECKS PASSED');
} finally {
  server.kill();
  try { adb('shell', 'am', 'force-stop', pkg); } catch {}
}
