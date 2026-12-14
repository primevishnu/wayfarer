package app.wayfarer.two;

import android.content.Context;
import android.location.Location;
import android.os.SystemClock;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;

/**
 * The exchange with the server, and what is currently known. Used by the sharing service (which
 * uploads) and by the open app (which only looks). One exchange runs at a time, so a Stop always
 * lands after any upload that was already on its way.
 */
final class Sync {
    static final long PEER_TTL = 24 * 3600_000L;   // matches the server: last-known locations live a day

    static final class PeerSnapshot {
        final JSONObject location;
        final long ageAtFetchMs;
        final long fetchedAtElapsedMs;

        PeerSnapshot(JSONObject location, long ageAtFetchMs, long fetchedAtElapsedMs) {
            this.location = location;
            this.ageAtFetchMs = ageAtFetchMs;
            this.fetchedAtElapsedMs = fetchedAtElapsedMs;
        }

        long ageNow() { return ageAtFetchMs + Math.max(0, SystemClock.elapsedRealtime() - fetchedAtElapsedMs); }
    }

    private static final Object IO_LOCK = new Object();
    private static final Object STATE_LOCK = new Object();
    private static final AtomicLong generation = new AtomicLong();

    static volatile Location own;            // this phone's latest fix; only collected while sharing
    static volatile long ownSentAt;          // elapsedRealtime of the last successful upload, 0 = none yet
    static volatile long uploadedFix = -1;   // elapsedRealtimeNanos of the last uploaded fix
    static volatile PeerSnapshot snapshot;   // the companion's latest decrypted location and its fetch timestamp
    static volatile boolean known, paired;   // known: the server has answered at least once
    static volatile String problem;          // why the last exchange failed, or null

    /** Thrown when the server says this pair no longer exists. */
    static final class Gone extends Exception {
        private static final long serialVersionUID = 1L;
    }

    static long ageMs(Location fix) { return Math.max(0, (SystemClock.elapsedRealtimeNanos() - fix.getElapsedRealtimeNanos()) / 1_000_000); }

    static boolean isOwnUploaded(Location fix) {
        return fix != null && fix.getElapsedRealtimeNanos() == uploadedFix;
    }

    static void clearPeerIfExpired(PeerSnapshot expired) {
        synchronized (STATE_LOCK) {
            if (snapshot == expired) snapshot = null;
        }
    }

    /** Uploads this phone's newest fix (only when `upload` is set and sharing is on), then fetches the companion's. */
    static void exchange(Context c, JSONObject pairing, boolean upload) throws Exception {
        final long opGen = generation.get();
        synchronized (IO_LOCK) {
            if (opGen != generation.get() || !Vault.current(pairing)) return;
            try {
                Location fix = own;
                if (upload && fix != null && Vault.enabled(c) && fix.getElapsedRealtimeNanos() != uploadedFix && ageMs(fix) < PEER_TTL) {
                    long seq = Vault.sequence(c);
                    JSONObject point = new JSONObject().put("lat", fix.getLatitude()).put("lon", fix.getLongitude())
                        .put("accuracy", fix.hasAccuracy() ? fix.getAccuracy() : -1).put("ageMs", ageMs(fix)).put("seq", seq);
                    Api.device(pairing, "/location", "PUT", new JSONObject().put("seq", seq).put("box", Vault.encrypt(pairing, point)));
                    synchronized (STATE_LOCK) {
                        if (opGen != generation.get() || !Vault.current(pairing)) return;
                        uploadedFix = fix.getElapsedRealtimeNanos();
                        ownSentAt = SystemClock.elapsedRealtime();
                    }
                }
                if (opGen != generation.get() || !Vault.current(pairing)) return;
                JSONObject answer = Api.device(pairing, "", "GET", null);
                if (opGen != generation.get() || !Vault.current(pairing)) return;
                JSONObject envelope = answer.optJSONObject("peer"), decoded = null;
                long age = 0;
                if (envelope != null) {
                    decoded = Vault.decrypt(pairing, envelope.getString("box"));
                    double lat = decoded.getDouble("lat"), lon = decoded.getDouble("lon");
                    if (Double.isNaN(lat) || Double.isNaN(lon) || Math.abs(lat) > 90 || Math.abs(lon) > 180) throw new SecurityException("Invalid location");
                    // The server cannot read locations, but it could hand back an old one. Never go backwards.
                    long seq = decoded.optLong("seq", 0);
                    if (seq <= 0 || seq < Vault.peerSeq(c)) throw new SecurityException("Outdated location");
                    age = Math.max(0, answer.getLong("serverTime") - envelope.getLong("receivedAt")) + Math.max(0, decoded.optLong("ageMs"));
                    if (age >= PEER_TTL) {
                        decoded = null;
                        age = 0;
                    } else if (seq > Vault.peerSeq(c) && opGen == generation.get()) {
                        Vault.peerSeq(c, pairing, seq);
                    }
                }
                synchronized (STATE_LOCK) {
                    if (opGen != generation.get() || !Vault.current(pairing)) return;
                    paired = answer.optBoolean("paired");
                    snapshot = decoded == null ? null : new PeerSnapshot(decoded, age, SystemClock.elapsedRealtime());
                    known = true;
                    problem = null;
                }
            } catch (Api.Failure failure) {
                if (opGen != generation.get() || !Vault.current(pairing)) return;
                if (failure.status == 401 || (failure.status == 404 && failure.gone)) {
                    synchronized (STATE_LOCK) {
                        if (opGen != generation.get() || !Vault.current(pairing)) return;
                        if (!Vault.markGone(c, pairing)) return;
                        snapshot = null; own = null; ownSentAt = 0; uploadedFix = -1; paired = false; problem = null;
                    }
                    throw new Gone();
                }
                synchronized (STATE_LOCK) {
                    if (opGen == generation.get()) problem = "Your server refused the request. " + failure.getMessage();
                }
                throw failure;
            } catch (SecurityException | java.security.GeneralSecurityException | org.json.JSONException unreadable) {
                synchronized (STATE_LOCK) {
                    if (opGen == generation.get()) problem = "Your companion's location could not be read. If this continues, pair again.";
                }
                throw unreadable;
            } catch (Exception offline) {
                synchronized (STATE_LOCK) {
                    if (opGen == generation.get()) problem = "Could not reach your server. Shown locations may be old.";
                }
                throw offline;
            }
        }
    }

    /** Removes this phone's location from the server. Runs after any upload already in flight. */
    static void withdraw(Context c, JSONObject pairing) {
        final long opGen = generation.get();
        synchronized (IO_LOCK) {
            if (opGen == generation.get()) {
                try { Api.device(pairing, "/location", "DELETE", new JSONObject().put("seq", Vault.sequence(c))); } catch (Exception ignored) {}
            }
            synchronized (STATE_LOCK) {
                if (opGen == generation.get()) {
                    own = null;
                    ownSentAt = 0;
                    uploadedFix = -1;
                }
            }
        }
    }

    /** Resets in-memory state immediately without blocking the caller on network I/O. */
    static void reset() {
        synchronized (STATE_LOCK) {
            generation.incrementAndGet();
            own = null; snapshot = null; ownSentAt = 0; known = false; paired = false; problem = null; uploadedFix = -1;
        }
    }
}
