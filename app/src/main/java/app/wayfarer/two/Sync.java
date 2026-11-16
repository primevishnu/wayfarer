package app.wayfarer.two;

import android.content.Context;
import android.location.Location;
import android.os.SystemClock;
import org.json.JSONObject;

/**
 * The exchange with the server, and what is currently known. Used by the sharing service (which
 * uploads) and by the open app (which only looks). One exchange runs at a time, so a Stop always
 * lands after any upload that was already on its way.
 */
final class Sync {
    static final long PEER_TTL = 24 * 3600_000L;   // matches the server: last-known locations live a day

    static volatile Location own;        // this phone's latest fix; only collected while sharing
    static volatile long ownSentAt;      // elapsedRealtime of the last successful upload, 0 = none yet
    static volatile JSONObject peer;     // the companion's latest location, decrypted: lat, lon, accuracy
    static volatile long peerSeenAt, peerAge;   // when it was fetched (elapsedRealtime), and its age then
    static volatile boolean known, paired;      // known: the server has answered at least once
    static volatile String problem;      // why the last exchange failed, or null
    private static long uploadedFix = -1;

    /** Thrown when the server says this pair no longer exists. */
    static final class Gone extends Exception {}

    static long ageMs(Location fix) { return Math.max(0, (SystemClock.elapsedRealtimeNanos() - fix.getElapsedRealtimeNanos()) / 1_000_000); }
    static long peerAgeNow() { return peerAge + Math.max(0, SystemClock.elapsedRealtime() - peerSeenAt); }

    /** Uploads this phone's newest fix (only when `upload` is set and sharing is on), then fetches the companion's. */
    static synchronized void exchange(Context c, JSONObject pairing, boolean upload) throws Exception {
        try {
            Location fix = own;
            if (upload && fix != null && Vault.enabled(c) && fix.getElapsedRealtimeNanos() != uploadedFix && ageMs(fix) < PEER_TTL) {
                long seq = Vault.sequence(c);
                JSONObject point = new JSONObject().put("lat", fix.getLatitude()).put("lon", fix.getLongitude())
                    .put("accuracy", fix.hasAccuracy() ? fix.getAccuracy() : -1).put("ageMs", ageMs(fix)).put("seq", seq);
                Api.device(pairing, "/location", "PUT", new JSONObject().put("seq", seq).put("box", Vault.encrypt(pairing, point)));
                uploadedFix = fix.getElapsedRealtimeNanos();
                ownSentAt = SystemClock.elapsedRealtime();
            }
            JSONObject answer = Api.device(pairing, "", "GET", null);
            JSONObject envelope = answer.optJSONObject("peer"), decoded = null;
            long age = 0;
            if (envelope != null) {
                decoded = Vault.decrypt(pairing, envelope.getString("box"));
                double lat = decoded.getDouble("lat"), lon = decoded.getDouble("lon");
                if (Double.isNaN(lat) || Double.isNaN(lon) || Math.abs(lat) > 90 || Math.abs(lon) > 180) throw new SecurityException("Invalid location");
                // The server cannot read locations, but it could hand back an old one. Never go backwards.
                long seq = decoded.optLong("seq", 0);
                if (seq < Vault.peerSeq(c)) throw new SecurityException("Outdated location");
                if (seq > Vault.peerSeq(c)) Vault.peerSeq(c, seq);
                age = Math.max(0, answer.getLong("serverTime") - envelope.getLong("receivedAt")) + Math.max(0, decoded.optLong("ageMs"));
            }
            paired = answer.optBoolean("paired");
            peer = decoded;
            peerAge = age;
            peerSeenAt = SystemClock.elapsedRealtime();
            known = true;
            problem = null;
        } catch (Api.Failure failure) {
            if (failure.status == 401 || (failure.status == 404 && failure.gone)) {
                Vault.enabled(c, false);
                Vault.gone(c, true);
                peer = null; own = null; paired = false; problem = null;
                throw new Gone();
            }
            problem = "Your server refused the request. " + failure.getMessage();
            throw failure;
        } catch (SecurityException | java.security.GeneralSecurityException | org.json.JSONException unreadable) {
            problem = "Your companion's location could not be read. If this continues, pair again.";
            throw unreadable;
        } catch (Exception offline) {
            problem = "Could not reach your server. Shown locations may be old.";
            throw offline;
        }
    }

    /** Removes this phone's location from the server. Runs after any upload already in flight. */
    static synchronized void withdraw(Context c, JSONObject pairing) {
        try { Api.device(pairing, "/location", "DELETE", new JSONObject().put("seq", Vault.sequence(c))); } catch (Exception ignored) {}
        own = null;
        ownSentAt = 0;
        uploadedFix = -1;
    }

    static synchronized void reset() {
        own = null; peer = null; ownSentAt = 0; peerAge = 0; peerSeenAt = 0; known = false; paired = false; problem = null; uploadedFix = -1;
    }
}
