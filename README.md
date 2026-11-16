# Wayfarer: A Private Atlas for Two

[![Latest Release](https://img.shields.io/github/v/release/primevishnu/wayfarer?label=Release&color=blue)](https://github.com/primevishnu/wayfarer/releases/latest)
[![License: MIT](https://img.shields.io/badge/License-MIT-green.svg)](LICENSE)
[![Platform](https://img.shields.io/badge/Platform-Android%208.0%2B-brightgreen.svg)](#2-install-the-app-on-both-phones)
[![Security](https://img.shields.io/badge/Encryption-End--to--End%20Encrypted-blueviolet.svg)](#privacy-details)

> **An Android app for exactly two people who choose to share their location with each other.**  
> It looks like a page from an old chart room: parchment, serif type and a compass rose whose needle points from you towards your companion. Private, lightweight (~45 KB), and server stores zero location history.

📦 **[Download Latest APK (Wayfarer-1.0.0.apk)](https://github.com/primevishnu/wayfarer/releases/latest)**


## What it does

- **Two people only.** One of you creates the pair, the other joins with a one-use
  invitation. Nobody else can be added.
- **Each of you decides.** Joining shares nothing. Each person taps **Begin sharing** and
  agrees before their location leaves their phone, and either can stop at any time.
- **Always visible.** While you share, Android shows a notification with a **Stop sharing**
  button. The app cannot share secretly.
- **Keeps going in the background.** Sharing continues with the app closed and the screen
  off, about once a minute. With **Resume after restart** switched on, it also starts again
  by itself after the phone restarts.
- **Last known position.** If a phone goes quiet (no signal, battery saving, lying still),
  the other person sees its last position and how old it is, for up to 24 hours.
- **Private by design.** Positions are encrypted on the phone. The server stores only each
  phone's latest position, cannot read it, and keeps no history.

The compass rose is drawn north-up and shows direction and distance, not a street map.
**Open in maps** hands your companion's position to the map app you pick.

## 1. Put the server online (once)

The two phones need a small online service to pass their encrypted positions through.
Nothing is bundled: you run your own, so nobody else is involved. Do this on a computer.

Either way, first make a **setup key**. Keep it private; it is what lets a phone create the
pair on your server.

```sh
node -e "console.log(require('crypto').randomBytes(32).toString('base64url'))"
```

### Option A: Cloudflare (free, no server to look after, no domain needed)

This runs the service on Cloudflare's free Workers plan. It was tested here in Cloudflare's
local runtime, not on a live Cloudflare account. If Cloudflare asks for a payment card when
you sign up or deploy, use Option B instead.

In this `wayfarer` folder:

```sh
npx wrangler login                    # opens the browser once; sign up or sign in, click Allow
npx wrangler deploy                   # prints your address: https://wayfarer.<your-name>.workers.dev
npx wrangler secret put SETUP_KEY     # paste the setup key you made above
```

Check that `https://wayfarer.<your-name>.workers.dev/healthz` shows `{"ok":true}`.

### Option B: your own Linux server (Docker)

You need a server with a public address, Docker Compose, and a domain name pointing at it.

1. Copy this `wayfarer` folder to the server. Open ports 80 and 443.
2. Copy `.env.example` to `.env`. Set `PUBLIC_DOMAIN` to your domain (without `https://`)
   and `SETUP_KEY` to the setup key you made above.
3. Run `docker compose up -d --build`. HTTPS certificates are obtained automatically.
4. Check that `https://your-domain/healthz` shows `{"ok":true}`.

Do not expose port 3000 directly, and do not switch on access logs that record request
headers.

## 2. Install the app on both phones

Copy `dist/Wayfarer-1.0.0.apk` to each phone (Android 8 or newer) and open it. Android asks
once to allow installing from that source. It needs no root.

## 3. Pair the two phones

| Phone A | Phone B |
| --- | --- |
| Tap **Create our pair**. Enter your server address and the setup key. | |
| Tap **Share** and send the invitation in a private chat. | |
| | Copy the invitation, open Wayfarer, tap **Join with an invitation**, and paste it if it is not already filled in. |
| | Tap **Review**, check the server shown, then **Join**. |

The invitation works once and expires after 15 minutes. If it expires, phone A taps
**Send a fresh invitation**. It contains the key that protects your positions, so send it
only to your one person.

## 4. Share

On each phone tap **Begin sharing**, read the notice, and tap **I agree, begin**. Allow
Location (choose **Precise** for accurate positions) and notifications.

For sharing that survives restarts, under **Keeping watch** tap **Resume after restart**.
Android then asks for two things:

- Location permission **Allow all the time**. Android requires it for an app to start
  location sharing without being opened.
- Switching battery saving off for Wayfarer, so Android does not put it to sleep.

**iQOO / vivo (OriginOS):** these phones stop background apps aggressively. Also open
Settings > Battery > Background power consumption management (wording varies) and allow
Wayfarer to run in the background, and allow Autostart if your phone offers it.

**Precision** switches between high (uses GPS, more battery) and battery saver (Wi-Fi and
mobile networks only, less exact outdoors).

## What to expect

- Updates arrive about once a minute while the phone has signal and a position fix.
- Android can still pause any app. When that happens the app says "Sharing was interrupted"
  and your companion sees your last known position with its age.
- If you **Stop sharing**, your position is removed from the server at once. Your companion
  may already have seen it.
- You can see your companion's shared position while your own sharing is off.
- If your companion disconnects the pair, your app tells you and offers **Forget this pair**.
- If a phone is lost or reset, create the pair again from the other phone: the app offers to
  replace the old pair, which locks the old phone out.

Wayfarer is a convenience for two people who trust each other. It is not an emergency or
safety device, and it must never be installed on someone's phone without their knowledge.

## How your positions are protected

- Each position is encrypted on the sending phone with AES-256-GCM. The key is created on
  phone A and travels only inside the invitation, never to the server.
- The server stores each phone's latest encrypted position and nothing older. It deletes a
  position after 24 hours, or immediately when that person stops sharing. A pair nobody has
  used for 30 days is deleted.
- Phones identify themselves with random credentials that the server stores only as hashes.
- On the phone, the pairing is encrypted with Android Keystore and excluded from backups.
- The server still sees when each phone connects and from which network address.
- An older position cannot be replayed to the app as if it were new.

This has not had an independent security review.

## For developers

```sh
npm test                                              # server tests (Node)
python scripts/build-apk.py --sdk C:\Android\Sdk      # dist/Wayfarer-<version>.apk
python scripts/build-apk.py --test --sdk C:\Android\Sdk
node tests/android-smoke.mjs --reboot                 # full check on a running emulator
```

- `server/core.mjs` holds the service logic, shared by `server/index.mjs` (Node) and
  `worker/index.mjs` (Cloudflare). To test the Cloudflare version: `npx wrangler dev --var
  SETUP_KEY:<key>`, then run the tests with `WAYFARER_URL` and `WAYFARER_SETUP_KEY` set.
- `app/` is the Android app: plain Java, no libraries, about 45 KB.
- **Keep `.signing/` private and backed up.** Updates must be signed with the same key.
  Raise `VERSION_CODE` in `scripts/build-apk.py` for each release.
- The Android test uses synthetic GPS and clears only the test app's data on the emulator.
  Never run it against a personal phone.
- See [AUDIT.md](AUDIT.md) for what was verified and what still needs real phones.

Research behind the design:
[location foreground services](https://developer.android.com/develop/background-work/services/fgs/service-types#location),
[background location permission](https://developer.android.com/develop/sensors-and-location/location/permissions/background),
[restrictions on starting foreground services from the background](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start),
[location and battery](https://developer.android.com/develop/sensors-and-location/location/battery),
[Doze and App Standby](https://developer.android.com/training/monitoring-device-state/doze-standby).

## Contributing

Contributions, feedback, and bug reports are welcome! Please open an issue or pull request.

## License

This project is licensed under the [MIT License](LICENSE).
