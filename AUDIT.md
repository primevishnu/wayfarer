# Wayfarer 1.0.0: what was verified

Date: 2026-11-16. Build: `dist/Wayfarer-1.0.0.apk` (targets Android 16, minimum Android 8).

## Verified

**Server (9 automated tests, `npm test`)**

- Only the setup key creates a pair; an existing pair is replaced only on explicit request.
- A pair holds exactly two devices; an invitation works once and expires after 15 minutes.
- Each device can read only the other's position; a late upload cannot undo a withdrawal.
- Either person can disconnect, which revokes both devices.
- Malformed and oversized requests are refused; one address is rate limited.
- A last-known position is kept 24 hours, then removed from memory and from the state file.
- State survives a server restart; credentials are stored only as hashes.
- The 5 tests that do not need a controllable clock also pass against the Cloudflare
  Worker in Cloudflare's local runtime (`wrangler dev`).

**Android app (Android 16 emulator, `node tests/android-smoke.mjs --reboot`)**

The test plays the companion over HTTP with its own copy of the encryption, so both
directions are checked by really decrypting what the other side sent.

- Starts unpaired; sharing is not offered before pairing.
- Joins by invitation after showing the server; joining uploads nothing.
- Shows the companion's decrypted position while its own sharing is off.
- After consent, uploads the phone's GPS fix; the companion decrypts the right coordinates,
  and the server's copy does not contain them in readable form.
- Shows distance and direction, and "Right beside you" when together.
- Refuses an older position replayed by the server, then recovers.
- Stop removes the position from the server at once.
- With "Resume after restart" on, sharing comes back after a real restart of the emulator
  without the app being opened, and uploads a fresh position.
- Notices that the companion disconnected, stops sharing, and can pair again.
- Creates a pair and offers a one-use invitation.

**Build**

- Android lint: no errors. One harmless warning (backup rules for Android below 12, already
  covered by `allowBackup="false"`).
- Release APK is signed, not debuggable, and refuses unencrypted connections.

## Not verified

- **Real phones.** Nothing has run on the iQOO or any physical phone. Long screen-off
  periods, battery use, GPS accuracy indoors and OriginOS background limits can only be
  judged there.
- **A live Cloudflare deployment.** The Worker ran only in the local runtime, and whether a
  new Cloudflare account can deploy it without a payment card was not confirmed.
- **The Docker deployment** was not started here (Docker is not running on this PC). Its
  server code is the tested Node server.
- **Android versions other than 16.** Code paths for Android 8 to 11 (no fused provider,
  older permission flows) were written to the documented APIs but not run.
- **Two smaller app paths:** filling the invitation in from the clipboard, and the "Replace the
  existing pair?" dialog. The server side of replacing is tested; the dialogs were not clicked.
- **The permission prompts.** The test grants permissions through adb, so the on-screen
  "Allow all the time" and battery prompts were not clicked through.

## Known limits

- Android may delay or stop any background app. The app shows this as "interrupted" and the
  companion sees the last known position with its age.
- Without "Resume after restart" (and its "Allow all the time" permission), sharing does not
  come back after a restart until the app is opened.
- The server sees connection times and network addresses, though not positions.
- A companion can record or misreport positions; encryption cannot prevent that.
- One server holds one pair.
